package com.factorytwin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.*;
import java.io.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** SPP projects share user/module entitlements but never create a scene, document or public resource. */
@Service
class PlantProjects {
  private static final String PROJECTS = """
      SELECT p.id,p.name,m.role FROM plant_projects p
      LEFT JOIN plant_project_members m ON m.tenant_id=p.tenant_id AND m.project_id=p.id AND m.user_id=?
      WHERE p.tenant_id=? AND (? OR m.user_id IS NOT NULL)
      """;
  private static final String VERSIONS = """
      SELECT id AS job,version,filename,status,stage,message,created_at FROM plant_versions
      WHERE project_id=? ORDER BY version DESC
      """;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final Auth auth;
  private final PlantFiles files;

  final PlantQueue queue;

  PlantProjects(JdbcTemplate db, TransactionTemplate tx, Auth auth, PlantFiles files) {
    this(db, tx, auth, files, new PlantQueue("api", ""));
  }

  @org.springframework.beans.factory.annotation.Autowired
  PlantProjects(JdbcTemplate db, TransactionTemplate tx, Auth auth, PlantFiles files, PlantQueue queue) {
    this.queue = queue;
    this.db = db;
    this.tx = tx;
    this.auth = auth;
    this.files = files;
  }

  static void requireModule(Auth.User user) {
    if (user.publicProjectId() != null || !user.canAccess("3d"))
      throw new ApiException(403, "plant_project_forbidden", "需要登录并获得三维模块授权。");
  }

  static ApiException missing() {
    return new ApiException(404, "plant_not_found", "未找到对应的 SPP 项目、版本或任务。");
  }

  private static String role(Auth.User user, Map<String,Object> row) {
    return user.admin() ? "owner" : user.projectRole((String)row.get("role"));
  }

  /** Must be called inside a transaction for writes. */
  Map<String,Object> access(Auth.User user, String id, boolean write, boolean lock) {
    requireModule(user);
    var rows = db.queryForList(PROJECTS + " AND p.id=?" + (lock ? " FOR UPDATE OF p" : ""),
        user.id(), user.tenant(), user.admin(), id);
    if (rows.isEmpty()) throw missing();
    var row = rows.getFirst();
    if (write && !Set.of("owner", "editor").contains(role(user, row)))
      throw new ApiException(403, "project_write_forbidden", "需要项目编辑权限。");
    return row;
  }

  private ObjectNode version(Map<String, Object> row) {
    return Json.obj("version", row.get("version"), "fileName", row.get("filename"),
        "status", row.get("status"), "stage", row.get("stage"), "message", row.get("message"),
        "createdAt", Json.timestamp(row.get("created_at")));
  }

  private ObjectNode project(Auth.User user, Map<String,Object> row, Map<String,Object> ver) {
    return version(ver).put("id", (String)row.get("id")).put("name", (String)row.get("name"))
        .put("projectRole",role(user, row));
  }

  ObjectNode list(Auth.User user) {
    requireModule(user);
    var rows = db.queryForList("WITH allowed AS (" + PROJECTS + """
        ) SELECT p.*,v.version,v.filename,v.status,v.stage,v.message,v.created_at
        FROM allowed p JOIN LATERAL (
          SELECT version,filename,status,stage,message,created_at FROM plant_versions
          WHERE project_id=p.id ORDER BY version DESC LIMIT 1
        ) v ON true ORDER BY v.created_at DESC,p.id
        """, user.id(), user.tenant(), user.admin());
    return Json.obj("projects", rows.stream().map(row -> project(user, row, row)).toList());
  }

  ObjectNode detail(Auth.User user, String id, String requested) {
    var row = access(user, id, false, false);
    var versions = db.queryForList(VERSIONS, id);
    var selected = versions.stream().filter(v -> requested == null || requested.equals(v.get("version").toString()))
        .findFirst().orElseThrow(PlantProjects::missing);
    ObjectNode result = project(user, row, selected).put("acceptsTopology", true).put("acceptsOrders", true);
    if ("ready".equals(selected.get("status"))) {
      var data = db.queryForList("""
          SELECT frames::text AS frames,order_sources::text AS order_sources,order_sources_scanned
          FROM plant_versions WHERE id=? AND status='ready'
          """, selected.get("job"));
      if (data.isEmpty()) throw missing();
      var manifest = data.getFirst();
      result.set("frames", Json.parse((String) manifest.get("frames")));
      result.set("orderSources", Json.parse((String) manifest.get("order_sources")));
      result.put("orderSourcesScanned", Boolean.TRUE.equals(manifest.get("order_sources_scanned")));
    }
    ObjectNode detail = Json.obj("versions", versions.stream().map(this::version).toList());
    detail.set("project", result);
    return detail;
  }

  void model(Auth.User user, String id, String version, String frame, HttpServletResponse response) throws IOException {
    access(user, id, false, false);
    var models = db.queryForList("""
        SELECT m.object_key,m.model_bytes FROM plant_versions v JOIN plant_frame_models m ON m.version_id=v.id
        WHERE v.project_id=? AND v.version::text=? AND m.frame_id=? AND v.status='ready'
        """, id, version, frame);
    if (models.isEmpty()) throw missing();
    var row = models.getFirst();
    files.stream((String)row.get("object_key"), (long)row.get("model_bytes"), "model/gltf-binary", response);
  }

  private Map<String, Object> latest(String id) {
    var rows = db.queryForList(VERSIONS + " LIMIT 1", id);
    if (rows.isEmpty()) throw missing();
    return rows.getFirst();
  }

  void reserve(Auth.User user) {
    db.queryForList("SELECT id FROM tenants WHERE id=? FOR UPDATE", user.tenant());
    int count = db.queryForObject("""
        WITH versions AS (
          SELECT v.id,v.status FROM plant_projects p JOIN plant_versions v ON v.project_id=p.id WHERE p.tenant_id=?
        ) SELECT (SELECT count(*) FROM versions WHERE status IN ('queued','processing')) +
          (SELECT count(*) FROM plant_runs r JOIN versions v ON r.version_id=v.id WHERE r.status IN ('queued','processing'))
        """, Integer.class, user.tenant());
    if (count >= 10) throw new ApiException(429, "plant_queue_full", "已有 10 个待处理任务，请稍后重试。");
  }

  static String filename(String name) {
    if (name == null || name.length() > 240 || name.length() <= 4 || !name.toLowerCase(Locale.ROOT).endsWith(".spp")
        || name.matches("(?s).*[/\\\\:\\p{Cntrl}].*") || name.substring(0, name.length()-4).isBlank())
      throw new ApiException(415, "plant_invalid_filename", "请选择文件名有效的 .spp 文件。");
    return name;
  }

  private int nextVersion(String id) {
    var current = latest(id);
    if (Set.of("queued", "processing").contains(current.get("status")))
      throw new ApiException(409, "plant_active", "此项目已有待解析版本，请稍后再上传。");
    return (int)current.get("version") + 1;
  }

  ObjectNode upload(Auth.User user, String existing, String name, MultipartFile file) throws IOException {
    requireModule(user);
    if (existing != null) {
      access(user, existing, true, false);
      nextVersion(existing);
    } else if (user.newProjectRole().isEmpty()) {
      throw new ApiException(403, "project_create_forbidden", "需要项目创建权限。");
    }
    String checkedName = existing == null ? Json.text(Json.obj("name", name), "name", 1, 120) : null;
    String filename = filename(file.getOriginalFilename());
    String key;
    try (var input = file.getInputStream()) {
      key = files.stage(input, file.getSize(), false);
    }
    return saveVersion(user, existing, checkedName, filename, key, file.getSize(), null);
  }

  private ObjectNode saveVersion(Auth.User user, String existing, String checkedName, String filename,
                                 String key, long size, Object original) {
    String id = existing == null ? Json.id() : existing;
    return tx.execute(st -> {
      int number = 1;
      if (existing == null) {
        reserve(user);
        db.update("INSERT INTO plant_projects(id,tenant_id,name) VALUES (?,?,?)", id, user.tenant(), checkedName);
        db.update("INSERT INTO plant_project_members(tenant_id,project_id,user_id,role) VALUES (?,?,?,?)",
            user.tenant(), id, user.id(), user.newProjectRole().orElseThrow());
      } else {
        access(user, id, true, true);
        if (original != null && !original.equals(latest(id).get("job"))) throw invalidRetry();
        reserve(user);
        number = nextVersion(id);
      }
      db.update("""
          INSERT INTO plant_versions(id,project_id,version,filename,object_key,source_bytes,stage) VALUES (?,?,?,?,?,?,?)
          """, Json.id(), id, number, filename, key, size, queue.stage);
      files.attach(key);
      auth.audit(user, id, original == null ? "plant.upload" : "plant.reimport",
          Json.obj("version", number, "bytes", size));
      return Json.obj("project", project(user, access(user, id, false, false), latest(id)));
    });
  }

  private static ApiException invalidRetry() {
    return new ApiException(409, "plant_retry_invalid", "仅可重试最新失败版本或重新识别旧版清单。");
  }

  ObjectNode retry(Auth.User user, String id) throws IOException {
    access(user, id, true, false);
    var current = latest(id);
    if ("ready".equals(current.get("status"))) {
      var legacy = db.queryForList("""
          SELECT object_key,source_bytes FROM plant_versions WHERE id=? AND status='ready'
            AND (NOT order_sources_scanned
              OR NOT EXISTS (SELECT 1 FROM jsonb_array_elements(frames) f WHERE jsonb_exists(f, 'controller'))
              OR NOT EXISTS (SELECT 1 FROM jsonb_array_elements(frames) f WHERE jsonb_exists(f, 'topology')))
          """, current.get("job"));
      if (legacy.isEmpty()) throw invalidRetry();
      var row = legacy.getFirst();
      long size = (long)row.get("source_bytes");
      String key = files.copySource((String)row.get("object_key"), size);
      return saveVersion(user,id,null,(String)current.get("filename"),key,size,current.get("job"));
    }
    if (!"failed".equals(current.get("status"))) throw invalidRetry();
    return tx.execute(st -> {
      var project = access(user, id, true, true);
      reserve(user);
      var row = latest(id);
      if (!current.get("job").equals(row.get("job"))) throw invalidRetry();
      int n = db.update("""
          UPDATE plant_versions SET status='queued',stage=?,message='等待重新解析',attempts=0
          WHERE id=? AND status='failed'
          """, queue.stage, row.get("job"));
      if (n != 1) throw invalidRetry();
      auth.audit(user, id, "plant.retry", Json.obj("version", row.get("version")));
      return Json.obj("project", project(user, project, latest(id)));
    });
  }

  void delete(Auth.User user, String id) {
    user.requireDelete();
    tx.executeWithoutResult(st -> {
      var project = access(user, id, true, true);
      if (!"owner".equals(role(user, project)))
        throw new ApiException(403, "project_owner_required", "仅项目所有者可删除项目。");
      int n = db.update("DELETE FROM plant_projects WHERE tenant_id=? AND id=?", user.tenant(), id);
      if (n != 1) throw missing();
      auth.audit(user, id, "plant.delete", Json.obj("name",project.get("name")));
    });
  }
}

@RestController
@RequestMapping("/api/v1/plant-projects")
class PlantProjectController {
  private final PlantProjects service;
  private final Auth auth;
  PlantProjectController(PlantProjects service, Auth auth) {
    this.service = service;
    this.auth = auth;
  }

  @AuditRemark("查看仿真项目列表")
  @GetMapping
  Object list(HttpServletRequest r) {
    return service.list(auth.require(r));
  }

  @AuditRemark("查看仿真项目详情")
  @GetMapping("/{id}")
  Object get(@PathVariable String id, @RequestParam(required=false) String version, HttpServletRequest r) {
    return service.detail(auth.require(r), id, version);
  }

  @AuditRemark("上传仿真模型")
  @PostMapping(consumes="multipart/form-data")
  @ResponseStatus(HttpStatus.ACCEPTED)
  Object create(@RequestParam String name, @RequestParam MultipartFile file, HttpServletRequest r) throws IOException {
    return service.upload(auth.require(r), null, name, file);
  }

  @AuditRemark("导入仿真模型新版本")
  @PostMapping(value="/{id}/versions", consumes="multipart/form-data")
  @ResponseStatus(HttpStatus.ACCEPTED)
  Object upload(@PathVariable String id, @RequestParam MultipartFile file, HttpServletRequest r) throws IOException {
    return service.upload(auth.require(r), id, null, file);
  }

  @AuditRemark("重新解析仿真模型")
  @PostMapping("/{id}/retry")
  @ResponseStatus(HttpStatus.ACCEPTED)
  Object retry(@PathVariable String id, HttpServletRequest r) throws IOException {
    return service.retry(auth.require(r), id);
  }

  @AuditRemark("删除仿真项目")
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void delete(@PathVariable String id, HttpServletRequest r) {
    service.delete(auth.require(r), id);
  }

  @AuditRemark("读取仿真框架模型")
  @GetMapping("/{id}/versions/{version}/frames/{frame}/model.glb")
  void model(@PathVariable String id, @PathVariable String version,
             @PathVariable String frame, HttpServletRequest r, HttpServletResponse response) throws IOException {
    service.model(auth.require(r), id, version, frame, response);
  }
}
