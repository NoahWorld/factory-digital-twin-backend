package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.regex.Pattern;

/** All scope and parameter authorization derives from the immutable imported manifest. */
final class PlantRunSpec {
  private final Map<String,JsonNode> frames = new LinkedHashMap<>();
  private final Map<String,Map<String,JsonNode>> nodes = new HashMap<>();
  private final Map<String,List<String>> ancestors = new HashMap<>();
  private final Set<String> roots = new LinkedHashSet<>();
  private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[Ee][+-]?\\d+)?");

  PlantRunSpec(JsonNode manifest) {
    for (var frame : manifest) {
      String id = frame.path("id").asText();
      Json.require(frames.put(id, frame) == null, "框架重复。");
      Map<String,JsonNode> byId = new HashMap<>();
      for (var node : frame.path("objects")) {
        String object = node.path("id").asText();
        Json.require(byId.put(object, node) == null, "同一框架内存在重复对象。");
      }
      nodes.put(id, byId);
    }
    for (var id : frames.keySet()) {
      List<String> chain = new ArrayList<>();
      for (String next=id; next!=null; next=frames.get(next).path("parentId").textValue()) {
        Json.require(frames.containsKey(next) && !chain.contains(next), "框架父级不存在或层次循环。");
        chain.add(next);
      }
      ancestors.put(id, chain);
      for (String ancestor : chain.reversed()) {
        if (frames.get(ancestor).path("controller").asBoolean(false)) {
          roots.add(ancestor);
          break;
        }
      }
    }
  }

  private Set<String> controllers(String selected) {
    if ("all".equals(selected)) {
      Json.require(!roots.isEmpty(), "未发现事件控制器，请确认模型或重新解析项目。");
      return roots;
    }
    Json.require(frames.containsKey(selected), "未找到指定版本内的框架。");
    for (String id : ancestors.get(selected)) {
      if (frames.get(id).path("controller").asBoolean(false)) return Set.of(id);
    }
    throw new ApiException(400, "invalid_input", "所选框架及其上级没有可用事件控制器。");
  }

  private JsonNode node(String frame, String object) {
    var byId = nodes.get(frame);
    Json.require(byId != null && byId.containsKey(object), "未找到当前版本中的设备。");
    return byId.get(object);
  }

  private boolean within(String frame, Set<String> scope) {
    return ancestors.containsKey(frame) && ancestors.get(frame).stream().anyMatch(scope::contains);
  }

  static String identifier(JsonNode obj, String key) {
    String s = Json.text(obj,key,1,64);
    Json.require(s.equals(obj.get(key).textValue()), "标识符不能含首尾空格。");
    return s;
  }

  // Old manifests recorded a conservative write probe in "editable". Only
  // consider existing numeric fields; Plant verifies the write on its copy.
  private static boolean hasNumericParameter(JsonNode device, String key) {
    String text = null;
    for (var param : device.path("parameters")) {
      if (!key.equals(param.path("key").textValue())) continue;
      if (text != null || !param.path("value").isTextual()) return false;
      text = param.path("value").textValue().strip();
    }
    return text != null && DECIMAL.matcher(text).matches() && Double.isFinite(Double.parseDouble(text));
  }

  private static void checkValue(JsonNode device, String key, JsonNode value) {
    double n = value.doubleValue();
    boolean allowed = switch (key) {
      case "ProcTime", "SetupTime", "Interval" -> n >= 0;
      case "Capacity" -> n > 0 && n == Math.floor(n);
      case "Number" -> "Source".equals(device.path("type").textValue()) && n >= -1 && n == Math.floor(n);
      case "Length", "Speed" -> n > 0;
      default -> false;
    };
    Json.require(allowed && n <= 1_000_000, "参数类型不支持或数值越界。");
  }

  // Lookups must not load a potentially large engineering manifest on every edit.
  // Submission additionally verifies scope, parameter permissions and numeric bounds.
  static void checkChangeShape(JsonNode changes) {
    Json.require(changes.isArray() && changes.size() <= 500, "每次仿真最多修改 500 个参数。");
    Set<List<String>> keys = new HashSet<>();
    boolean hasFlow=false;
    for (var change : changes) {
      if (PlantProgram.KEY.equals(change.path("key").asText())) {
        Json.require(!hasFlow,"一次仿真只能选择一个控制程序。");
        hasFlow=true;
        PlantProgram.check(change);
      } else if ("BehaviorFlow".equals(change.path("key").asText())) {
        Json.require(!hasFlow,"单次仿真只能选择一棵物流行为树。");
        hasFlow=true;
        checkFlow(change);
      } else Json.fields(change, "frameId","objectId","key","value");
      String frame = identifier(change,"frameId"), object = identifier(change,"objectId");
      String key = identifier(change,"key");
      Json.require(keys.add(List.of(frame,object,key)), "不能重复提交同一参数。");
      var value = change.path("value");
      Json.require(value.isNumber() && Double.isFinite(value.doubleValue()), "变更参数必须为有限数字。");
    }
  }

  // Only finite, ordered actions cross the worker boundary. Indexes also
  // disambiguate order in the JSONB containment query for matching results.
  private static void checkFlow(JsonNode flow) {
    Json.fields(flow,"frameId","objectId","key","value","treeId","outletId","steps");
    identifier(flow,"treeId");
    identifier(flow,"outletId");
    var steps=flow.path("steps");
    Json.require(steps.isArray() && steps.size()>=2 && steps.size()<=32,"物流动作需要 2 至 32 步。");
    if ("waitCount".equals(steps.get(0).path("kind").asText())) {
      Json.integer(flow,"value",1,1_000_000);
      Json.require(steps.size()==2 && "stopFeed".equals(steps.get(1).path("kind").asText()),
          "出口计数达标后只能停止供料。");
      Json.fields(steps.get(0),"index","kind");
      Json.fields(steps.get(1),"index","kind","value");
      Json.integer(steps.get(0),"index",0,0);
      Json.integer(steps.get(1),"index",1,1);
      Json.integer(steps.get(1),"value",0,0);
      return;
    }
    Json.integer(flow,"value",1,10000);
    int phase=0, index=0;
    for(var step:steps){
      Json.fields(step,"index","kind","value");
      Json.integer(step,"index",index,index);
      index++;
      String kind=step.path("kind").asText();
      if("wait".equals(kind) && phase!=1) Json.integer(step,"value",0,86400);
      else if("feedOne".equals(kind) && phase==0 && !step.has("value")) phase=1;
      else if("waitExit".equals(kind) && phase==1 && !step.has("value")) phase=2;
      else throw new ApiException(400,"invalid_input","应依次执行单件上料、等待出货。");
    }
    Json.require(phase==2,"物流动作缺少上料或等待出货。");
  }

  void checkChanges(String selected, JsonNode changes) {
    var controllers = controllers(selected);
    Set<String> scope = "all".equals(selected) ? controllers : Set.of(selected);
    checkChangeShape(changes);
    boolean schedule=false, conflict=false, targetMode=false;
    for (var change : changes) {
      if (change.path("key").asText().startsWith("Behavior")) conflict=true;
      String frame = change.get("frameId").textValue(), object = change.get("objectId").textValue();
      String key = change.get("key").textValue();
      Json.require(within(frame, scope), "设备不属于所选框架及其子级。");
      if (PlantProgram.KEY.equals(key)) {
        var root=controllers.stream().filter(id->within(frame,Set.of(id))).findFirst().orElseThrow();
        for(var list:List.of(change.path("slots"),change.path("steps"))) for(var address:list){
          if(!address.has("objectId"))continue;
          String fid=identifier(address,"frameId"),kind=identifier(address,"kind");
          Json.require(within(fid,scope)&&within(fid,Set.of(root)),"行为树设备需要位于同一事件控制器范围内。");
          var target=node(fid,identifier(address,"objectId"));
          if(PlantProgram.PARAMETERS.contains(kind))
            Json.require(hasNumericParameter(target,kind) && (!kind.equals("Number")||target.path("type").asText().equals("Source")),"设备参数绑定无效。");
          else Json.require(target.path("type").asText().equals(kind.equals("feedOne")?"Source":"Drain"),"供料源或出口绑定无效。");
        }
        continue;
      }
      var device = node(frame, object);
      if ("SmtTarget".equals(key)) {
        Json.require(!targetMode && selected.equals(frame) && "执行模式".equals(device.path("name").asText())
            && "DataTable".equals(device.path("type").asText()),"请使用支持自动补料的双线工厂。");
        Json.integer(change,"value",1,2);
        targetMode=true;
        continue;
      }
      if (key.matches("SmtA([1-9]|1[0-9]|20)")) {
        schedule=true;
        Json.require(frames.containsKey(selected) &&
            ".模型.SMT_Orders".equals(frames.get(selected).path("path").asText()) &&
            selected.equals(frames.get(frame).path("parentId").asText()) &&
            frames.get(frame).path("name").asText().matches("line[12]") &&
            "下板机".equals(device.path("name").asText()) && "Drain".equals(device.path("type").asText()),
            "排产必须绑定 SMT 主场景下的产线成品出口。");
        Json.integer(change,"value",1,1_000_000);
        continue;
      }
      if ("Number".equals(key)) conflict=true;
      if ("BehaviorFlow".equals(key)) {
        Json.require("Source".equals(device.path("type").asText()),"上料控制只能使用供料源。");
        if ("waitCount".equals(change.at("/steps/0/kind").asText()))
          Json.require(hasNumericParameter(device,"Number"),"停止供料需要可用的投料数量参数。");
        checkOutlet(selected,frame,identifier(change,"outletId"));
        continue;
      }
      checkValue(device, key, change.path("value"));
      Json.require(hasNumericParameter(device, key), "未找到参数或其原值不是可修改的数值。");
    }
    Json.require(!targetMode || schedule,"自动补料需要指定排产订单。");
    Json.require(!schedule || !conflict,"订单排产不能同时使用行为树或手动投料数量。");
  }

  // Called after validation. Only numeric device overrides, never scripts or full manifests.
  JsonNode parameterAudit(JsonNode changes) {
    var result=Json.M.createArrayNode();
    for (var change:changes) {
      String key=change.path("key").asText();
      if (!Set.of("Number","ProcTime","SetupTime","Interval","Capacity","Length","Speed").contains(key)) continue;
      String frame=change.path("frameId").asText(), object=change.path("objectId").asText();
      for (var p:node(frame,object).path("parameters")) {
        if (key.equals(p.path("key").asText()))
          result.add(Json.obj("frame",frame,"device",object,"key",key,
              "before",Double.parseDouble(p.path("value").asText().strip()),"after",change.path("value")));
      }
    }
    return result;
  }

  void checkOutlet(String selected, String frame, String object) {
    var controllers = controllers(selected);
    Set<String> scope = "all".equals(selected) ? controllers : Set.of(selected);
    Json.require(within(frame, scope) && "Drain".equals(node(frame, object).path("type").asText()),
        "请选择当前仿真范围内的有效出口。");
  }

  // One budget per run, including all controllers in a whole-scene calculation.
  private static final class ResultBudget {
    int segments = 50_000, poses = 20_000, channels = 3_000, samples = 100_000;
  }

  static final Set<String> DYNAMIC_KINDS = Set.of(
      "display","variable","state","position","rotation","visible","count","chart");

  private static boolean finite(JsonNode value) {
    return value.isNumber() && Double.isFinite(value.doubleValue());
  }

  // Both pose and rotation arrays end with a quaternion in x,y,z,w order.
  private static void checkVector(JsonNode value, int size, boolean quaternion) {
    Json.require(value.isArray() && value.size() == size, "动态坐标或姿态维度无效。");
    boolean nonzero = false;
    for (int i=0; i<size; i++) {
      var component = value.get(i);
      Json.require(finite(component), "动态坐标或姿态必须是有限数值。");
      if (i >= size-4 && component.doubleValue() != 0) nonzero = true;
    }
    Json.require(!quaternion || nonzero, "旋转四元数不能全部为零。");
  }

  static void checkSample(String kind, JsonNode value) {
    switch (kind) {
      case "position" -> checkVector(value,3,false);
      case "rotation" -> checkVector(value,4,true);
      default -> {
        if (value.isTextual()) {
          var s = value.textValue();
          Json.require(s.codePointCount(0,s.length()) <= 128 && s.codePoints().noneMatch(c ->
              Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE),
              "动态文本最多允许 128 个字符，不能包含控制字符。");
        } else Json.require(finite(value) || value.isBoolean(), "动态值必须是数字、文本或布尔值。");
      }
    }
  }

  private void checkDynamics(JsonNode dynamics, Set<String> scope, double elapsed, ResultBudget budget) {
    Json.fields(dynamics,"step","channels");
    var step = dynamics.path("step");
    Json.require(finite(step) && step.doubleValue() > 0, "动态采样步长必须是正数。");
    var channels = dynamics.path("channels");
    Json.require(channels.isArray() && channels.size() <= budget.channels, "动态通道无效或超过 3000 条。");
    budget.channels -= channels.size();
    Set<List<String>> keys = new HashSet<>();
    for (var channel : channels) {
      Json.fields(channel,"frameId","objectId","kind","points");
      String frame = identifier(channel,"frameId"), object = identifier(channel,"objectId");
      String kind = identifier(channel,"kind");
      Json.require(within(frame,scope) && DYNAMIC_KINDS.contains(kind), "动态通道超出范围或类型无效。");
      node(frame,object);
      Json.require(keys.add(List.of(frame,object,kind)), "同一对象的动态通道重复。");
      var points = channel.path("points");
      Json.require(points.isArray() && !points.isEmpty() && points.size() <= budget.samples,
          "动态采样缺失或超过 100000 点。");
      budget.samples -= points.size();
      double previous = -1;
      for (var point : points) {
        Json.require(point.isArray() && point.size() == 2 && finite(point.get(0)), "动态采样格式无效。");
        double time = point.get(0).doubleValue();
        Json.require(time >= 0 && time <= elapsed && time > previous, "动态采样时间必须递增且在仿真范围内。");
        checkSample(kind,point.get(1));
        previous = time;
      }
    }
  }

  private static void checkMover(JsonNode mover, JsonNode points, ResultBudget budget) {
    Json.fields(mover,"kind","poses");
    String kind = identifier(mover,"kind");
    Json.require("worker".equals(kind) || "transporter".equals(kind), "移动对象类型无效。");
    var poses = mover.path("poses");
    Json.require(poses.isArray() && !poses.isEmpty() && poses.size() <= budget.poses,
        "移动对象姿态缺失或超过 20000 点。");
    budget.poses -= poses.size();
    int segment = 0;
    double previous = -1;
    for (var pose : poses) {
      checkVector(pose,8,true);
      double time = pose.get(0).doubleValue();
      // Segments and poses are both sorted. Skip gaps and treat each segment as [start,end).
      while (segment < points.size() && time >= points.get(segment).get(1).doubleValue()) segment++;
      Json.require(time > previous && segment < points.size() && time >= points.get(segment).get(0).doubleValue(),
          "移动对象姿态时间必须递增且属于当前回放轨迹。");
      previous = time;
    }
  }

  private void checkReplay(JsonNode replay, Set<String> scope, double elapsed, ResultBudget budget) {
    Json.fields(replay,"step","tracks");
    Json.integer(replay,"step",1,86400);
    var tracks = replay.path("tracks");
    Json.require(tracks.isArray() && tracks.size() <= budget.segments, "回放轨迹列表无效或超过上限。");
    Set<Long> ids = new HashSet<>();
    for (var track : tracks) {
      Json.fields(track,"id","points","mover");
      Json.require(ids.add(Json.integer(track,"id",0,9_007_199_254_740_991L)), "回放轨迹编号重复。");
      var points = track.path("points");
      Json.require(points.isArray() && !points.isEmpty() && points.size() <= budget.segments,
          "回放片段缺失或超过 50000 段。");
      budget.segments -= points.size();
      double previousEnd = 0;
      for (var point : points) {
        Json.require(point.isArray() && point.size() == 4 && point.get(0).isNumber()
            && point.get(1).isNumber() && point.get(2).isTextual() && point.get(3).isTextual(),
            "回放片段格式无效。");
        double start = point.get(0).doubleValue(), end = point.get(1).doubleValue();
        Json.require(previousEnd <= start && start < end && end <= elapsed, "回放片段时间重叠或越界。");
        String frame = point.get(2).textValue();
        Json.require(within(frame,scope), "回放片段超出仿真范围。");
        node(frame,point.get(3).textValue());
        previousEnd = end;
      }
      if (track.has("mover")) checkMover(track.get("mover"),points,budget);
    }
  }

  void checkResult(String selected, int seconds, JsonNode result) {
    checkResult(selected,seconds,result,Json.M.createArrayNode());
  }

  void checkResult(String selected,int seconds,JsonNode result,JsonNode changes) {
    boolean target=false,until=false;
    var cells=new HashMap<String,Integer>();
    for(var c:changes){
      String key=c.path("key").asText();
      if("SmtTarget".equals(key)){
        target=true;
        until=c.path("value").asInt()==2;
      } else if(key.startsWith("SmtA")){
        cells.put(c.path("frameId").asText()+"/"+key.substring(4),c.path("value").asInt());
      }
    }
    checkResult(selected,seconds,result,target);
    for(var scope:result.path("scopes")){
      boolean early=scope.path("seconds").asDouble()<seconds;
      if(!scope.has("completedAt")){
        Json.require(!early || cells.isEmpty(),"排产未达到目标，不能提前结束。");
        continue;
      }
      double done=scope.path("completedAt").asDouble(), elapsed=scope.path("seconds").asDouble();
      Json.require(!cells.isEmpty() && scope.path("completedAt").isNumber() && done>0 && done<=elapsed
          && (until ? done==elapsed : !early),"订单完工时间与执行条件不一致。");
      for(var line:scope.path("smtLines")) for(var p:line.path("products")){
        var qty=cells.remove(line.path("frameId").asText()+"/"+p.path("product").asInt());
        Json.require(qty!=null && qty==p.path("planned").asInt() && qty==p.path("good").asInt(),
            "完工产品与订单不符。");
      }
      Json.require(cells.isEmpty(),"订单仍有产品未完成。");
    }
  }

  private void checkResult(String selected, int seconds, JsonNode result, boolean target) {
    Json.fields(result,"scopes","warnings");
    var warnings = result.path("warnings");
    Json.require(warnings.isArray() && warnings.size() <= 1024, "仿真提示列表无效。");
    for (var msg : warnings)
      Json.require(msg.isTextual() && msg.textValue().length() <= 1024 && msg.textValue().chars().noneMatch(c -> c < 32),
          "仿真提示无效。");
    checkScopes(selected, seconds, result.path("scopes"), false,target);
  }

  void checkLiveScope(String selected, int seconds, JsonNode scope) {
    // A whole-scene job visits one controller at a time. A live snapshot is not the final result.
    checkScopes(selected, seconds, Json.M.createArrayNode().add(scope), true,false);
  }

  private void checkSmtReport(JsonNode scope, String root, Set<String> allowed, boolean target) {
    Set<String> expected=new HashSet<>();
    frames.forEach((id,f)->{
      if(root.equals(f.path("parentId").asText()) && f.path("name").asText().matches("line[12]") &&
          within(id,allowed)) expected.add(id);
    });
    var lines=scope.path("smtLines");
    Json.require(lines.isArray() && !expected.isEmpty() && lines.size()==expected.size(),"产能报告缺少产线。");
    for(var report:lines){
      Json.fields(report,"frameId","products","stations");
      String id=identifier(report,"frameId");
      Json.require(expected.remove(id),"产能报告中的产线重复或越界。");
      var products=report.path("products");
      Json.require(products.isArray() && products.size()<=20,"产品统计无效。");
      Set<Long> seen=new HashSet<>();
      long good=0,rejected=0;
      for(var p:products){
        Json.fields(p,"product","planned","fed","good","rejected","printRejects","placementRejects");
        Json.require(seen.add(Json.integer(p,"product",1,20)),"重复的产品统计。");
        long planned=Json.integer(p,"planned",1,1_000_000);
        long fed=Json.integer(p,"fed",0,target ? Integer.MAX_VALUE : planned);
        long ok=Json.integer(p,"good",0,fed);
        long bad=Json.integer(p,"rejected",0,fed-ok);
        Json.require(fed-bad<=planned,"扣除不良后的投料超出产品计划。");
        long split=Json.integer(p,"printRejects",0,fed)+Json.integer(p,"placementRejects",0,fed);
        Json.require(split>=bad && split<=fed-ok,"分流计数与投料数量不一致。");
        good+=ok;
        rejected+=bad;
      }
      var totals=new HashMap<>(Map.of("下板机",good,"不良品出口",rejected));
      for(var output:scope.path("outputs")) if(id.equals(output.path("frameId").asText())){
        String name=node(id,identifier(output,"objectId")).path("name").asText();
        Json.require(Objects.equals(totals.remove(name),output.path("count").longValue()),"产品统计与出口计数不符。");
      }
      Json.require(totals.isEmpty(),"缺少产线出口。");
      Set<String> stations=new HashSet<>();
      nodes.get(id).forEach((key,n)->{if("Station".equals(n.path("type").asText()))stations.add(key);});
      var entries=report.path("stations");
      Json.require(entries.isArray() && entries.size()==stations.size() && entries.size()>=1 && entries.size()<=64,
          "工位数量与模型不符。");
      for(var row:entries){
        Json.fields(row,"objectId","working","waiting","blocking","pausing","stopped","count");
        Json.require(stations.remove(identifier(row,"objectId")),"统计工位重复或越界。");
        Json.integer(row,"count",0,40_000_000);
        double total=0;
        for(String field:List.of("working","waiting","blocking","pausing","stopped")){
          var time=row.path(field);
          Json.require(time.isNumber() && time.doubleValue()>=0,"工位时长无效。");
          total+=time.doubleValue();
        }
        Json.require(total<=scope.path("seconds").doubleValue()+0.001,"工位累计时长超过仿真时间。");
      }
    }
  }

  private void checkScopes(String selected, int seconds, JsonNode scopes, boolean partial, boolean target) {
    var remaining = new HashSet<>(controllers(selected));
    Json.require(scopes.isArray() && (partial || scopes.size() == remaining.size()), "仿真结果范围与任务不一致。");
    var budget = new ResultBudget();
    Set<List<String>> outputs = new HashSet<>();
    for (var scope : scopes) {
      Json.fields(scope,"frameId","seconds","outputs","replay","dynamics","smtLines","completedAt");
      Json.require(!scope.has("completedAt") || (!partial && scope.has("smtLines")),"完工时间需要产能报告。");
      String id = identifier(scope,"frameId");
      Json.require(remaining.remove(id), "事件控制器重复或超出任务范围。");
      var elapsed = scope.path("seconds");
      Json.require(elapsed.isNumber() && elapsed.doubleValue() >= 0 && elapsed.doubleValue() <= seconds,
          "仿真实际时长不在任务范围内。");
      var allowed = Set.of("all".equals(selected) ? id : selected);
      if (scope.has("replay"))
        checkReplay(scope.get("replay"), allowed, elapsed.doubleValue(), budget);
      if (scope.has("dynamics"))
        checkDynamics(scope.get("dynamics"), allowed, elapsed.doubleValue(), budget);
      Json.require(scope.path("outputs").isArray(), "出口列表无效。");
      for (var output : scope.get("outputs")) {
        Json.fields(output,"frameId","objectId","count");
        String frame = identifier(output,"frameId"), object = identifier(output,"objectId");
        Json.require(within(frame,allowed) && "Drain".equals(node(frame,object).path("type").asText()),
            "结果包含未识别的出口或超出仿真范围。");
        Json.require(outputs.add(List.of(frame,object)), "重复的出口记录。");
        Json.integer(output,"count",0,9_007_199_254_740_991L);
      }
      if(scope.has("smtLines")){
        Json.require(!partial && ".模型.SMT_Orders".equals(frames.get(id).path("path").asText()),
            "仅双线工厂的最终结果可附带产能报告。");
        checkSmtReport(scope,id,allowed,target);
      }
    }
  }
}
