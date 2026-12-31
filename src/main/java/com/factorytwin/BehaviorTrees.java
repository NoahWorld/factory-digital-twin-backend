package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** Private behavior tree drafts. Bindings are references only; nothing is fetched or executed here. */
@RestController
@RequestMapping("/api/v1/behavior-trees")
class BehaviorTrees {
  private static final int MAX_TREES = 50;
  private static final int MAX_NODES = 500;
  private static final int MAX_BYTES = 256 * 1024;
  private static final Pattern TREE_ID = Pattern.compile(
      "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
  private static final Set<String> RESERVED = Set.of("__proto__", "prototype", "constructor");
  private static final Set<String> KINDS = Set.of(
      "root", "sequence", "selector", "parallel", "race", "condition", "guard", "repeat",
      "retry", "invert", "alwaysSuccess", "timeout", "wait", "set", "add", "log", "subtree",
      "device", "success", "failure", "feedOne", "waitExit","pause","stop");
  private static final Set<String> OPERATORS = Set.of("==", "!=", ">", ">=", "<", "<=");
  private static final RowMapper<ObjectNode> ROW = (rs, index) -> Json.obj(
      "id", rs.getString("id"), "revision", rs.getLong("revision"),
      "document", Json.parse(rs.getString("document")),
      "updatedAt", Json.timestamp(rs.getTimestamp("updated_at")));

  private final Auth auth;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;

  BehaviorTrees(Auth auth, JdbcTemplate db, TransactionTemplate tx) {
    this.auth = auth;
    this.db = db;
    this.tx = tx;
  }

  private Auth.User access(HttpServletRequest request, boolean write) {
    var user = auth.require(request);
    PlantProjects.requireModule(user);
    if (write && user.newProjectRole().isEmpty())
      throw new ApiException(403, "behavior_tree_forbidden", "需要三维项目编辑权限。");
    return user;
  }

  @AuditRemark("查看行为树库")
  @GetMapping
  ObjectNode list(HttpServletRequest request) {
    var user = access(request, false);
    String scope = Auth.ownerScope(db, user, auth.token(request));
    return Json.obj("trees", db.query("""
        SELECT id,revision,document,updated_at FROM behavior_trees
        WHERE tenant_id=? AND owner_id=? AND owner_scope=? ORDER BY updated_at DESC,id
        """, ROW, user.tenant(), user.id(), scope));
  }

  @AuditRemark("保存行为树")
  @PutMapping("/{id}")
  ObjectNode save(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    var user = access(request, true);
    Json.fields(body, "revision", "document");
    long revision = Json.integer(body, "revision", 0, 9_007_199_254_740_990L);
    String scope = Auth.ownerScope(db, user, auth.token(request));
    String json = validate(id, body.path("document"));
    return tx.execute(status -> {
      if (revision == 0) {
        // Serialize the quota check and insertion across simultaneous tabs for this owner only.
        db.queryForObject("SELECT id FROM users WHERE tenant_id=? AND id=? FOR UPDATE",
            String.class, user.tenant(), user.id());
        int count = db.queryForObject("SELECT count(*) FROM behavior_trees WHERE tenant_id=? AND owner_id=? AND owner_scope=?",
            Integer.class, user.tenant(), user.id(), scope);
        if (count >= MAX_TREES)
          throw new ApiException(409, "behavior_tree_limit", "最多保存 " + MAX_TREES + " 份行为树。");
      }
      var rows = revision == 0
          ? db.query("""
              INSERT INTO behavior_trees(tenant_id,owner_id,owner_scope,id,document) VALUES(?,?,?,?,?::jsonb)
              ON CONFLICT DO NOTHING RETURNING id,revision,document,updated_at
              """, ROW, user.tenant(), user.id(), scope, id, json)
          : db.query("""
              UPDATE behavior_trees SET document=?::jsonb,revision=revision+1,updated_at=now()
              WHERE tenant_id=? AND owner_id=? AND owner_scope=? AND id=? AND revision=?
              RETURNING id,revision,document,updated_at
              """, ROW, json, user.tenant(), user.id(), scope, id, revision);
      if (rows.isEmpty()) throw conflict();
      auth.audit(user, null, "behavior_tree.save", Json.obj("id", id, "revision", revision + 1));
      return Json.obj("tree", rows.getFirst());
    });
  }

  @AuditRemark("删除行为树")
  @DeleteMapping("/{id}")
  ObjectNode delete(@PathVariable String id, @RequestParam(defaultValue = "") String revision,
      HttpServletRequest request) {
    var user = access(request, true);
    user.requireDelete();
    Json.require(TREE_ID.matcher(id).matches(), "行为树编号无效。");
    Json.require(revision.matches("[1-9][0-9]{0,15}"), "请提交有效的行为树修订号。");
    String scope = Auth.ownerScope(db, user, auth.token(request));
    long expected = Long.parseLong(revision);
    return tx.execute(status -> {
      int count = db.update("""
          DELETE FROM behavior_trees WHERE tenant_id=? AND owner_id=? AND owner_scope=? AND id=? AND revision=?
          """, user.tenant(), user.id(), scope, id, expected);
      if (count != 1) throw conflict();
      auth.audit(user, null, "behavior_tree.delete", Json.obj("id", id, "revision", expected));
      return Json.obj("deleted", true);
    });
  }

  private static ApiException conflict() {
    return new ApiException(409, "behavior_tree_conflict", "行为树已变更或删除，请刷新后重试。");
  }

  // Drafts can be disconnected or lack action parameters. The runtime checks execution semantics.
  static String validate(String id, JsonNode doc) {
    Json.fields(doc, "id", "name", "nodes", "variables", "bindings");
    Json.require(TREE_ID.matcher(id).matches() && id.equals(doc.path("id").textValue()), "行为树编号无效。");
    text(doc.path("name"), 80, false);
    var nodes = doc.path("nodes");
    Json.require(nodes.isArray() && nodes.size() <= MAX_NODES, "节点列表无效或超过 500 个。");
    var ids = new HashSet<String>();
    for (var node : nodes) {
      Json.fields(node, "id", "name", "kind", "x", "y", "children",
          "breakpoint", "key", "value", "op", "treeId", "message", "target","until");
      if(node.has("until"))Json.require(node.get("until").isBoolean() && Set.of("condition","guard").contains(node.path("kind").asText()),"条件模式无效。");
      var nodeId = identifier(node.path("id"), 256);
      Json.require(ids.add(nodeId), "节点编号重复。");
      Json.require(KINDS.contains(node.path("kind").asText("")), "节点类型无效。");
      text(node.path("name"), 256, false);
      number(node.path("x"));
      number(node.path("y"));
      var children = node.path("children");
      Json.require(children.isArray() && children.size() <= MAX_NODES, "子节点列表无效。");
      for (var child : children) identifier(child, 256);
      if (node.has("breakpoint")) Json.require(node.get("breakpoint").isBoolean(), "断点值无效。");
      if (node.has("value")) number(node.get("value"));
      if (node.has("op")) Json.require(OPERATORS.contains(node.get("op").asText("")), "比较符无效。");
      if (node.has("key") && !"".equals(node.get("key").textValue())) identifier(node.get("key"), 64);
      if (node.has("treeId")) text(node.get("treeId"), 256, true);
      if (node.has("message")) text(node.get("message"), 1024, true);
      if (node.has("target")) {
        var target=node.path("target");
        Json.require(Set.of("root","feedOne","waitExit").contains(node.path("kind").asText()),"此节点不能绑定产线设备。");
        Json.fields(target,"projectId","version","frameId","objectId","label");
        identifier(target.path("projectId"),100);
        Json.integer(target,"version",1,Integer.MAX_VALUE);
        identifier(target.path("frameId"),64);
        identifier(target.path("objectId"),64);
        text(target.path("label"),256,false);
      }
    }

    var variables = doc.path("variables");
    Json.require(variables.isObject() && variables.size() <= 256, "变量表无效或超过 256 项。");
    variables.fields().forEachRemaining(entry -> {
      identifier(TextNode.valueOf(entry.getKey()), 64);
      number(entry.getValue());
    });
    if (doc.has("bindings")) {
      var bindings = doc.get("bindings");
      Json.require(bindings.isObject() && bindings.size() <= variables.size(), "测点绑定表无效。");
      bindings.fields().forEachRemaining(entry -> {
        Json.require(variables.has(entry.getKey()), "测点绑定必须对应现有变量。");
        var binding = entry.getValue();
        Json.fields(binding, "projectId", "versionId", "point");
        text(binding.path("projectId"), 100, false);
        text(binding.path("versionId"), 100, false);
        text(binding.path("point"), 512, false);
      });
    }
    var json = doc.toString();
    Json.require(json.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES, "行为树不能超过 256 KiB。");
    return json;
  }

  private static void number(JsonNode value) {
    Json.require(value.isNumber() && Double.isFinite(value.doubleValue()), "需要有限数值。");
  }

  private static String identifier(JsonNode value, int max) {
    String key = text(value, max, false);
    Json.require(!RESERVED.contains(key) && key.strip().equals(key), "节点或变量标识无效。");
    return key;
  }

  private static String text(JsonNode value, int max, boolean allowEmpty) {
    String s = value.textValue();
    Json.require(s != null && s.length() <= max && (allowEmpty || !s.isBlank())
        && s.codePoints().noneMatch(c -> c < 32 || c == 127 || Character.getType(c) == Character.SURROGATE),
        "文本格式无效或超过 " + max + " 个字符。");
    return s;
  }
}
