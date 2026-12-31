package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.bind.annotation.*;

/** A tenant's equipment types are reusable. Only a project's own bindings travel with its snapshots. */
@RestController
@RequestMapping("/api/v1/equipment")
class EquipmentLibrary {
  private final Projects projects;
  private final DataConfiguration data;

  EquipmentLibrary(Projects projects,DataConfiguration data) {
    this.projects = projects;
    this.data = data;
  }

  private static boolean manager(Auth.User user) {
    return user.admin() || "delivery_manager".equals(user.role());
  }

  private Auth.User access(HttpServletRequest request, boolean manage) {
    var user = projects.auth.require(request);
    if (user.publicProjectId() != null || (!user.canAccess("2d") && !user.canAccess("3d"))
        || (manage && !manager(user)))
      throw new ApiException(403,"library_forbidden","当前账号无权执行此操作。");
    return user;
  }

  static void attach(Projects projects, Auth.User user, String project, List<ObjectNode> assets) {
    if (assets.isEmpty()) return;
    var byId = new HashMap<String,ObjectNode>();
    for (var asset : assets) byId.put(asset.path("id").asText(),asset);
    projects.db.query("""
        SELECT i.asset_id,p.id,p.name,p.model_id,p.attributes::text,b.name,b.items::text
        FROM equipment_instances i
        JOIN equipment_products p ON p.tenant_id=i.tenant_id AND p.id=i.product_id
        LEFT JOIN equipment_panels b ON b.tenant_id=p.tenant_id AND b.id=p.panel_id
        WHERE i.tenant_id=? AND i.project_id=?
        """, rs -> {
          var asset = byId.get(rs.getString(1));
          if (asset != null) {
            var definition = Json.obj("name",rs.getString(3),"modelId",rs.getString(4),
                "attributes",Json.parse(rs.getString(5)),"panel",rs.getString(6) == null ? null :
                Json.obj("name",rs.getString(6),"items",Json.parse(rs.getString(7))));
            asset.put("productId",rs.getString(2)).set("equipment",definition);
          }
        },user.tenant(),project);
  }

  @AuditRemark("查看设备库")
  @GetMapping
  ObjectNode list(HttpServletRequest request) {
    var user = access(request,false);
    var panels = projects.db.query("""
        SELECT id,name,revision,items::text FROM equipment_panels WHERE tenant_id=? ORDER BY updated_at DESC,id
        """,(rs,i) -> Json.obj("id",rs.getString(1),"name",rs.getString(2),"revision",rs.getInt(3),
          "items",Json.parse(rs.getString(4))),user.tenant());
    var products = projects.db.query("""
        SELECT id,name,revision,model_id,attributes::text,panel_id FROM equipment_products
        WHERE tenant_id=? ORDER BY updated_at DESC,id
        """,(rs,i) -> Json.obj("id",rs.getString(1),"name",rs.getString(2),"revision",rs.getInt(3),
          "modelId",rs.getString(4),"attributes",Json.parse(rs.getString(5)),"panelId",rs.getString(6)),user.tenant());
    var usage = projects.db.query("""
        SELECT i.product_id,i.project_id,p.name,a.asset_key,a.body->>'name'
        FROM equipment_instances i
        JOIN assets a ON a.tenant_id=i.tenant_id AND a.project_id=i.project_id AND a.id=i.asset_id
        JOIN projects p ON p.tenant_id=i.tenant_id AND p.id=i.project_id
        WHERE i.tenant_id=? AND ((? AND p.project_type='2d') OR (? AND p.project_type='3d'))
        AND (? OR EXISTS (SELECT 1 FROM project_members m
            WHERE m.tenant_id=p.tenant_id AND m.project_id=p.id AND m.user_id=?))
        ORDER BY p.name,a.asset_key
        """,(rs,i) -> Json.obj("productId",rs.getString(1),"projectId",rs.getString(2),"project",rs.getString(3),
          "assetId",rs.getString(4),"name",rs.getString(5)),user.tenant(),user.canAccess("2d"),
          user.canAccess("3d"),user.admin(),user.id());
    return Json.obj("products",products,"panels",panels,"usage",usage,"canManage",manager(user));
  }

  private static String clean(JsonNode n,String key,int min,int max) {
    String value = Json.text(n,key,min,max);
    Json.require(value.equals(n.path(key).asText()),key+" 不能包含首尾空格。");
    return value;
  }

  static void fields(JsonNode list,boolean panel) {
    Json.require(list.isArray() && list.size() >= 1 && list.size() <= (panel ? 24 : 64),
        panel ? "面板需要 1 到 24 个组件。" : "产品需要 1 到 64 项属性。");
    var keys = new HashSet<String>();
    boolean[][] occupied = new boolean[8][12];
    for (var item : list) {
      String key = clean(item,"key",1,80);
      Json.require(key.matches("[A-Za-z][A-Za-z0-9._:-]*"),"指标标识须符合数据绑定格式。");
      clean(item,"label",1,40);
      clean(item,"unit",0,16);
      if (panel) {
        Json.fields(item,"kind","key","label","unit","color","animated","max","x","y","w","h");
        Json.require(Set.of("lamp","metric","bar","trend","gauge","text").contains(item.path("kind").asText()),
            "不支持此面板组件。");
        Json.require(item.path("animated").isBoolean() && item.path("color").asText().matches("#[0-9a-fA-F]{6}"),
            "面板组件样式无效。");
        Json.integer(item,"max",1,1_000_000_000);
        long w = Json.integer(item,"w",2,12), h = Json.integer(item,"h",2,8);
        int x = (int) Json.integer(item,"x",0,12-w);
        int y = (int) Json.integer(item,"y",0,8-h);
        for (int row=y; row<y+h; row++) for (int col=x; col<x+w; col++) {
          Json.require(!occupied[row][col],"面板组件不能重叠。");
          occupied[row][col] = true;
        }
      } else {
        Json.fields(item,"key","label","unit","type");
        Json.require(keys.add(key),"产品属性标识不可重复。");
        Json.require(Set.of("number","string","boolean").contains(item.path("type").asText()),"不支持此属性类型。");
      }
    }
  }

  static void compatible(JsonNode attributes, JsonNode items) {
    var types = new HashMap<String,String>();
    for (var a : attributes) types.put(a.path("key").asText(),a.path("type").asText());
    for (var tile : items) {
      String type = types.get(tile.path("key").asText());
      if (type == null || (!"number".equals(type) && Set.of("trend","gauge","bar").contains(tile.path("kind").asText())))
        throw new ApiException(409,"equipment_binding_invalid","面板绑定与产品指标不匹配。");
    }
  }

  private static ApiException conflict(String message) {
    return new ApiException(409,"equipment_conflict",message);
  }

  private static void changed(int count) {
    if (count != 1) throw conflict("记录已变更，请刷新后重试。");
  }

  void requireProduct(Auth.User user,String id) {
    Json.require(!projects.db.queryForList("SELECT id FROM equipment_products WHERE tenant_id=? AND id=? FOR KEY SHARE",
        user.tenant(),id).isEmpty(),"引用的产品或面板不存在。");
  }

  @AuditRemark("新建设备产品或面板")
  @PostMapping("/{kind:products|panels}")
  ObjectNode create(@PathVariable String kind,@RequestBody JsonNode body,HttpServletRequest request) {
    return save(access(request,true),kind,null,body);
  }

  @AuditRemark("更新设备产品或面板")
  @PutMapping("/{kind:products|panels}/{id}")
  ObjectNode update(@PathVariable String kind,@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request) {
    return save(access(request,true),kind,id,body);
  }

  private ObjectNode save(Auth.User user,String kind,String existing,JsonNode body) {
    String name = clean(body,"name",1,80), id = existing == null ? Json.id() : existing;
    long revision = Json.integer(body,"revision",existing == null ? 0 : 1,existing == null ? 0 : Integer.MAX_VALUE-1);
    try {
      return projects.tx.execute(st -> {
        if ("panels".equals(kind)) {
          Json.fields(body,"name","revision","items");
          fields(body.path("items"),true);
          String items = body.get("items").toString();
          if (existing == null) projects.db.update(
              "INSERT INTO equipment_panels(id,tenant_id,name,items) VALUES(?,?,?,?::jsonb)",id,user.tenant(),name,items);
          else {
            // Serialize with product saves before checking all existing uses.
            changed(projects.db.update("""
                UPDATE equipment_panels SET name=?,items=?::jsonb,revision=revision+1,updated_at=now()
                WHERE tenant_id=? AND id=? AND revision=?
                """,name,items,user.tenant(),id,revision));
            for (var attributes : projects.db.queryForList(
                "SELECT attributes::text FROM equipment_products WHERE tenant_id=? AND panel_id=?",
                String.class,user.tenant(),id))
              compatible(Json.parse(attributes),body.get("items"));
          }
        } else {
          Json.fields(body,"name","revision","modelId","panelId","attributes");
          fields(body.path("attributes"),false);
          String attributes = body.get("attributes").toString();
          String modelId = clean(body,"modelId",0,128);
          Json.require(modelId.isEmpty() || projects.contracts.builtin(modelId) != null,"请选择可用的公共模型。");
          String panelId = body.hasNonNull("panelId") ? clean(body,"panelId",1,64) : null;
          if (panelId != null) {
            var panel = projects.db.queryForList(
                "SELECT items::text FROM equipment_panels WHERE tenant_id=? AND id=? FOR SHARE",
                String.class,user.tenant(),panelId);
            Json.require(!panel.isEmpty(),"引用的面板不存在。");
            compatible(body.get("attributes"),Json.parse(panel.getFirst()));
          }
          if (existing == null) projects.db.update("""
              INSERT INTO equipment_products(id,tenant_id,name,model_id,panel_id,attributes)
              VALUES(?,?,?,?,?,?::jsonb)
              """,id,user.tenant(),name,modelId,panelId,attributes);
          else changed(projects.db.update("""
              UPDATE equipment_products SET name=?,model_id=?,panel_id=?,attributes=?::jsonb,revision=revision+1,updated_at=now()
              WHERE tenant_id=? AND id=? AND revision=?
              """,name,modelId,panelId,attributes,user.tenant(),id,revision));
        }
        projects.auth.audit(user,null,"equipment."+kind+".save",Json.obj("id",id,"revision",revision+1));
        return Json.obj("id",id,"revision",revision+1);
      });
    } catch (DataIntegrityViolationException e) {
      throw conflict("名称已存在或引用已变更，请检查后保存。");
    }
  }

  @AuditRemark("删除设备产品或面板")
  @DeleteMapping("/{kind:products|panels}/{id}")
  ObjectNode remove(@PathVariable String kind,@PathVariable String id,@RequestParam int revision,HttpServletRequest request) {
    var user = access(request,true);
    user.requireDelete();
    String table = "panels".equals(kind) ? "equipment_panels" : "equipment_products";
    try {
      return projects.tx.execute(st -> {
        changed(projects.db.update("DELETE FROM "+table+" WHERE tenant_id=? AND id=? AND revision=?",user.tenant(),id,revision));
        projects.auth.audit(user,null,"equipment."+kind+".delete",Json.obj("id",id));
        return Json.obj("deleted",true);
      });
    } catch (DataIntegrityViolationException e) {
      throw conflict("仍有引用，请先解除关联再删除。");
    }
  }

  @AuditRemark("设置设备产品关联")
  @PostMapping("/projects/{project}/instances")
  ObjectNode assign(@PathVariable String project,@RequestBody JsonNode body,HttpServletRequest request) {
    var user = access(request,false);
    Json.fields(body,"productId","recordId","previousProductId","assetId","name");
    String product = body.hasNonNull("productId") ? clean(body,"productId",1,64) : null;
    boolean create = !body.hasNonNull("recordId");
    Json.require(!create || product != null,"请选择产品。");
    if (product == null) user.requireDelete();
    projects.access(user,project,true);
    try {
      return projects.tx.execute(st -> {
        projects.lock(user,project);
        var target = projects.access(user,project,true);
        Json.require("2d".equals(target.path("projectType").asText()) || product == null,
            "独立 3D 场景请通过关联的 2D 项目管理设备。");
        if (product != null) requireProduct(user,product);
        String record = create ? data.save(user,project,"assets",null,Json.obj(
            "name",clean(body,"name",1,120),"assetId",clean(body,"assetId",1,80),
            "assetType","equipment","metadata",Json.obj())).path("id").asText()
            : clean(body,"recordId",1,64);
        if (!create) data.row(user,project,"assets",record);
        var previous = projects.db.queryForList("""
            SELECT product_id FROM equipment_instances WHERE tenant_id=? AND project_id=? AND asset_id=?
            """,String.class,user.tenant(),project,record);
        if (!Objects.equals(previous.isEmpty() ? null : previous.getFirst(),body.path("previousProductId").textValue()))
          throw conflict("设备的关联已改变，请刷新后重试。");
        if (product == null) {
          changed(projects.db.update("DELETE FROM equipment_instances WHERE tenant_id=? AND project_id=? AND asset_id=?",
              user.tenant(),project,record));
        } else {
          projects.db.update("""
              INSERT INTO equipment_instances(tenant_id,project_id,asset_id,product_id) VALUES(?,?,?,?)
              ON CONFLICT(asset_id) DO UPDATE SET product_id=excluded.product_id
              """,user.tenant(),project,record,product);
        }
        projects.auth.audit(user,project,"equipment.assign",Json.obj("asset",record,"product",product));
        return Json.obj("id",record,"productId",product);
      });
    } catch (DataIntegrityViolationException e) {
      throw conflict("设备编号已存在或引用已失效。");
    }
  }
}
