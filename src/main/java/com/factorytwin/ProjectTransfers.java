package com.factorytwin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class ProjectTransfers {
  private final Projects p;
  private final ProjectArchives archives;
  private static final RowMapper<ObjectNode> SUMMARY = (rs, i) -> Json.obj(
      "id", rs.getString("id"), "name", rs.getString("name"), "revision", rs.getLong("revision"),
      "projectType", rs.getString("project_type"), "updatedAt", Json.timestamp(rs.getTimestamp("updated_at")));
  private static final String COLUMNS = "id,name,revision,project_type,updated_at";
  private static final String OWNER = "tenant_id=? AND owner_id=? AND owner_scope=?";

  ProjectTransfers(Projects p, ProjectArchives archives) {
    this.p = p;
    this.archives = archives;
  }

  private Auth.User creator(HttpServletRequest request) {
    var user = p.auth.require(request);
    if (user.publicProjectId() != null || user.newProjectRole().isEmpty())
      throw new ApiException(403, "project_create_forbidden", "需要新建项目权限。");
    return user;
  }

  @AuditRemark("导出工程包")
  @GetMapping("/projects/{id}/export")
  ObjectNode export(@PathVariable String id, HttpServletRequest request) {
    var user = p.auth.require(request);
    return p.tx.execute(status -> {
      var archive = archives.snapshot(user,id);
      p.auth.audit(user,id,"project.export",Json.obj("name",archive.path("name"),"format","dtproject"));
      return archive;
    });
  }

  @AuditRemark("复制工程")
  @PostMapping("/projects/{id}/copy")
  @ResponseStatus(HttpStatus.CREATED)
  ObjectNode copy(@PathVariable String id, @RequestBody ObjectNode body, HttpServletRequest request) {
    var user = creator(request);
    Json.fields(body, "name");
    String name = Json.text(body, "name", 2, 100);
    return p.tx.execute(status -> archives.restore(user, name, archives.snapshot(user, id)));
  }

  @AuditRemark("导入工程包")
  @PostMapping("/projects/import")
  @ResponseStatus(HttpStatus.CREATED)
  ObjectNode restore(@RequestBody ObjectNode body, HttpServletRequest request) {
    var user = creator(request);
    Json.fields(body, "name", "archive");
    return p.tx.execute(status -> archives.restore(user, Json.text(body, "name", 2, 100), body.path("archive")));
  }

  @AuditRemark("查看模板列表")
  @GetMapping("/project-templates")
  ObjectNode list(HttpServletRequest request) {
    var user = creator(request);
    String scope = Auth.ownerScope(p.db, user, p.auth.token(request));
    var items = p.db.query("SELECT " + COLUMNS + " FROM project_templates WHERE " + OWNER
        + " AND ((project_type='2d' AND ?) OR (project_type='3d' AND ?)) ORDER BY updated_at DESC,id",
        SUMMARY, user.tenant(), user.id(), scope, user.canAccess("2d"), user.canAccess("3d"));
    return Json.obj("items", items);
  }

  private String lock(Auth.User user, String scope, String id, long revision) {
    var rows = p.db.queryForList("SELECT project_type FROM project_templates WHERE " + OWNER
        + " AND id=? AND revision=? FOR UPDATE", String.class, user.tenant(), user.id(), scope, id, revision);
    if (rows.isEmpty() || !user.canAccess(rows.getFirst()))
      throw new ApiException(409, "project_template_conflict", "模板已更新、已删除或不可访问，请刷新后再试。");
    return rows.getFirst();
  }

  @AuditRemark("保存工程模板")
  @PostMapping("/project-templates")
  @ResponseStatus(HttpStatus.CREATED)
  ObjectNode save(@RequestBody ObjectNode body, HttpServletRequest request) {
    var user = creator(request);
    Json.fields(body, "name", "projectId");
    String scope = Auth.ownerScope(p.db, user, p.auth.token(request));
    String name = Json.text(body, "name", 1, 80);
    String project = Json.text(body, "projectId", 1, 120);
    return p.tx.execute(status -> {
      p.db.queryForObject("SELECT id FROM users WHERE tenant_id=? AND id=? FOR UPDATE",
          String.class, user.tenant(), user.id());
      if (p.db.queryForObject("SELECT count(*) FROM project_templates WHERE " + OWNER,
          Integer.class, user.tenant(), user.id(), scope) >= 50)
        throw new ApiException(409, "project_template_limit", "个人模板已达 50 份。");
      var archive = archives.snapshot(user, project);
      String id = Json.id();
      var result = p.db.queryForObject("""
          INSERT INTO project_templates(tenant_id,owner_id,owner_scope,id,name,project_type,archive)
          VALUES(?,?,?,?,?,?,?::jsonb) RETURNING
          """ + COLUMNS, SUMMARY, user.tenant(), user.id(), scope, id, name,
          archive.path("projectType").asText(), archive.toString());
      p.auth.audit(user, project, "project_template.save", Json.obj("id", id));
      return Json.obj("template", result);
    });
  }

  @AuditRemark("更新工程模板")
  @PatchMapping("/project-templates/{id}")
  ObjectNode update(@PathVariable String id, @RequestBody ObjectNode body, HttpServletRequest request) {
    var user = creator(request);
    Json.fields(body, "name", "revision", "projectId");
    String scope = Auth.ownerScope(p.db, user, p.auth.token(request));
    String name = Json.text(body, "name", 1, 80);
    long revision = Json.integer(body, "revision", 1, 9_007_199_254_740_990L);
    return p.tx.execute(status -> {
      String type = lock(user, scope, id, revision);
      String replacement = null;
      if (body.has("projectId")) {
        user.requireDelete();
        var archive = archives.snapshot(user, Json.text(body, "projectId", 1, 120));
        Json.require(type.equals(archive.path("projectType").asText()), "请选择相同类型的项目更新模板。");
        replacement = archive.toString();
      }
      var result = p.db.queryForObject("UPDATE project_templates SET name=?,archive=coalesce(?::jsonb,archive),"
          + "revision=revision+1,updated_at=now() WHERE " + OWNER + " AND id=? RETURNING " + COLUMNS,
          SUMMARY, name, replacement, user.tenant(), user.id(), scope, id);
      p.auth.audit(user, null, "project_template.update", Json.obj("id", id, "revision", revision + 1));
      return Json.obj("template", result);
    });
  }

  @AuditRemark("根据模板创建工程")
  @PostMapping("/project-templates/{id}/create")
  @ResponseStatus(HttpStatus.CREATED)
  ObjectNode instantiate(@PathVariable String id, @RequestBody ObjectNode body, HttpServletRequest request) {
    var user = creator(request);
    Json.fields(body, "name", "revision");
    String scope = Auth.ownerScope(p.db, user, p.auth.token(request));
    String name = Json.text(body, "name", 2, 100);
    long revision = Json.integer(body, "revision", 1, 9_007_199_254_740_990L);
    return p.tx.execute(status -> {
      lock(user, scope, id, revision);
      String json = p.db.queryForObject("SELECT archive::text FROM project_templates WHERE " + OWNER
          + " AND id=?", String.class, user.tenant(), user.id(), scope, id);
      var result = archives.restore(user, name, Json.parse(json));
      p.auth.audit(user, result.at("/project/id").asText(), "project_template.create",
          Json.obj("id", id, "revision", revision));
      return result;
    });
  }

  @AuditRemark("删除工程模板")
  @DeleteMapping("/project-templates/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void remove(@PathVariable String id, @RequestParam(defaultValue = "") String revision, HttpServletRequest request) {
    var user = creator(request);
    user.requireDelete();
    Json.require(revision.matches("[1-9][0-9]{0,15}"), "请提供有效的模板修订号。");
    String scope = Auth.ownerScope(p.db, user, p.auth.token(request));
    p.tx.executeWithoutResult(status -> {
      lock(user, scope, id, Long.parseLong(revision));
      p.db.update("DELETE FROM project_templates WHERE " + OWNER + " AND id=?", user.tenant(), user.id(), scope, id);
      p.auth.audit(user, null, "project_template.delete", Json.obj("id", id));
    });
  }
}
