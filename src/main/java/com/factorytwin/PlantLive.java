package com.factorytwin;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Ephemeral latest snapshot. Final results are still validated and committed by /complete. */
@Service
class PlantLive {
  static final int MAX_BYTES = 1024 * 1024;
  private final JdbcTemplate db;
  private final StringRedisTemplate redis;
  private final LinkedHashMap<String,PlantRunSpec> manifests = new LinkedHashMap<>(4,0.75f,true);

  PlantLive(JdbcTemplate db, StringRedisTemplate redis) {
    this.db = db;
    this.redis = redis;
  }

  // The version manifest is immutable. Avoid fetching megabytes of model data on every sample.
  private synchronized PlantRunSpec spec(String version) {
    var cached = manifests.get(version);
    if (cached != null) return cached;
    String frames = db.queryForObject("SELECT frames::text FROM plant_versions WHERE id=?",String.class,version);
    if (frames == null) throw PlantWorker.expired();
    var spec = new PlantRunSpec(Json.parse(frames));
    if (manifests.size() >= 2) manifests.pollFirstEntry();
    manifests.put(version,spec);
    return spec;
  }

  private static String key(String id, int attempt) {
    return "plant:live:" + id + ":" + attempt;
  }

  // A retried task starts a fresh sequence. Never expose the lease secret in Redis or the browser.
  static final DefaultRedisScript<Long> STORE = new DefaultRedisScript<>("""
      local last = redis.call('HMGET', KEYS[1], 'sequence', 'frame', 'seconds')
      if last[1] and tonumber(last[1]) >= tonumber(ARGV[1]) then return 0 end
      if last[2] == ARGV[2] and tonumber(last[3]) > tonumber(ARGV[3]) then return 0 end
      -- Keep each HSET single-field for older standalone Redis installations.
      redis.call('HSET', KEYS[1], 'sequence', ARGV[1])
      redis.call('HSET', KEYS[1], 'frame', ARGV[2])
      redis.call('HSET', KEYS[1], 'seconds', ARGV[3])
      redis.call('HSET', KEYS[1], 'payload', ARGV[4])
      redis.call('EXPIRE', KEYS[1], 120)
      return 1
      """, Long.class);

  static final DefaultRedisScript<String> LATEST = new DefaultRedisScript<>("""
      local seq = redis.call('HGET', KEYS[1], 'sequence')
      if seq and tonumber(seq) > tonumber(ARGV[1]) then return redis.call('HGET', KEYS[1], 'payload') end
      return nil
      """,String.class);

  boolean publish(String id, String lease, JsonNode body) {
    if (lease == null || lease.isBlank()) throw PlantWorker.expired();
    Json.fields(body,"sequence","scope");
    long sequence = Json.integer(body,"sequence",1,9_007_199_254_740_991L);
    var scope = body.path("scope");
    var rows = db.queryForList("""
        SELECT version_id,frame_id,seconds,attempts FROM plant_runs
        WHERE id=? AND live AND status='processing' AND lease_owner=? AND lease_until>clock_timestamp()
        """,id,lease);
    if (rows.isEmpty()) throw PlantWorker.expired();
    var row = rows.getFirst();
    spec((String)row.get("version_id")).checkLiveScope((String)row.get("frame_id"), (int)row.get("seconds"), scope);
    int attempt = (int)row.get("attempts");
    String payload = Json.obj("type","snapshot","runId",id,"attempt",attempt,"sequence",sequence,"scope",scope).toString();
    if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
      throw new ApiException(413,"plant_snapshot_too_large","实时预览单帧不能超过 1 MiB。");
    return Long.valueOf(1).equals(redis.execute(STORE, List.of(key(id,attempt)), Long.toString(sequence),
        scope.path("frameId").textValue(),scope.path("seconds").asText(),payload));
  }

  // 0 means waiting for a worker, -1 means finished. Only an unexpired attempt can be read.
  int attempt(String project, String id) {
    var rows = db.queryForList("""
        SELECT CASE WHEN r.status IN ('ready','failed') THEN -1
                    WHEN r.status='processing' AND r.lease_until>clock_timestamp() THEN r.attempts
                    ELSE 0 END AS attempt
        FROM plant_runs r JOIN plant_versions v ON v.id=r.version_id
        WHERE v.project_id=? AND r.id=? AND r.live
        """, Integer.class, project, id);
    if (rows.isEmpty()) throw PlantProjects.missing();
    return rows.getFirst();
  }

  String latest(String id, int attempt, long previous) {
    return redis.execute(LATEST, List.of(key(id,attempt)), Long.toString(previous));
  }
}
