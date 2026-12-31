package com.factorytwin;

import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The strict profile is process-wide. Deploy it on both ingest and application nodes. */
@Component
@DependsOnDatabaseInitialization
final class TwinTransport implements InitializingBean {
  static final boolean STRICT=switch(System.getenv().getOrDefault("TWIN_STRICT_TLS","false").toLowerCase(Locale.ROOT)){
    case "true" -> true;
    case "false" -> false;
    default -> throw new IllegalArgumentException("Expected true or false for TWIN_STRICT_TLS");
  };
  private final JdbcTemplate db;
  private final TwinProtection protection;
  private final String mode;

  TwinTransport(JdbcTemplate db,TwinProtection protection,@Value("${twin.mode}") String mode,
      @Value("${spring.datasource.url}") String url) {
    this.db=db;
    this.protection=protection;
    this.mode=mode;
    if(STRICT && !verifiedDatabase(url))
      throw new IllegalStateException("TWIN_STRICT_TLS requires a PostgreSQL URL with sslmode=verify-full.");
    if(STRICT && api() && !protection.enabled())
      throw new IllegalStateException("TWIN_STRICT_TLS requires TWIN_DATA_KEYS_FILE on API nodes.");
  }

  static boolean verifiedDatabase(String url) {
    // No duplicate driver properties, custom socket factories or certificate bypass switches.
    return url.matches("jdbc:postgresql://[^?#]+[?]sslmode=verify-full(&sslrootcert=[^&#]+)?");
  }

  static void requireSecureSource(String endpoint,boolean strict){
    if(strict && !(endpoint.startsWith("https://") || endpoint.startsWith("wss://")
        || endpoint.startsWith("mqtts://") || endpoint.startsWith("jdbc:postgresql://")))
      throw new ApiException(400,"twin_tls_required","安全模式下采集端必须使用加密连接。");
  }

  private boolean api(){return "api".equals(mode)||"online-api".equals(mode);}

  @Override public void afterPropertiesSet() {
    if(STRICT && !Boolean.TRUE.equals(db.queryForObject(
        "SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()",Boolean.class)))
      throw new IllegalStateException("Database TLS not active.");
    if(!api())return;
    // Missing historical keys must not silently restart a previously protected API in plaintext mode.
    for(String id:db.queryForList("""
        SELECT DISTINCT key_id FROM plant_monitor_samples WHERE key_id IS NOT NULL
        UNION SELECT DISTINCT note_key_id FROM plant_orders WHERE note_key_id IS NOT NULL
        """,String.class)) protection.requireKey(id);
  }
}
