package com.factorytwin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Key material comes only from a mounted secret. Its path and contents never enter API responses. */
@Component
final class TwinProtection {
  private static final Set<String> STATES = Set.of("working","idle","blocked","setup","failed",
      "paused","stopped","waiting","running","off","on","fault","offline","starved");
  private final SecureRandom random = new SecureRandom();
  private final Map<String,SecretKeySpec> keys = new HashMap<>();
  private final String active;

  TwinProtection(@Value("${TWIN_DATA_KEYS_FILE:}") String file) {
    if (file.isBlank()) {
      active=null;
      return;
    }
    try {
      var keyring = Json.M.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
          DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(Files.readString(Path.of(file)));
      active=keyring.path("active").asText("");
      var entries=keyring.path("keys").fields();
      while(entries.hasNext()){
        var entry=entries.next();
        var bytes=Base64.getDecoder().decode(entry.getValue().asText());
        if (!entry.getKey().matches("[a-zA-Z0-9_-]{1,48}") || bytes.length!=32)
          throw new IllegalArgumentException();
        keys.put(entry.getKey(),new SecretKeySpec(bytes,"AES"));
        Arrays.fill(bytes,(byte)0);
      }
      if(!keys.containsKey(active)) throw new IllegalArgumentException();
    } catch (IOException | RuntimeException ex) {
      throw new IllegalStateException("Invalid TWIN_DATA_KEYS_FILE. Check key identifiers and 32-byte keys.");
    }
  }

  boolean enabled(){ return active!=null; }
  String keyId(){ return active; }

  void requireKey(String id){
    if(!keys.containsKey(id)) throw new IllegalStateException("Missing a required historical twin data key.");
  }

  // Bind each encrypted value to its type, owning version and immutable row identity.
  static String frame(Object version,String source,java.sql.Timestamp at){
    return Json.obj("frame",version,"source",source,"at",at.toInstant().toString()).toString();
  }
  static String note(Object version,Object order){
    return Json.obj("version",version,"order",order).toString();
  }

  private Cipher cipher(int mode,String id,byte[] iv,String scope) throws GeneralSecurityException {
    var key=keys.get(id);
    if(key==null)throw new ApiException(503,"twin_key_unavailable","数据密钥不可用，请联系管理员。");
    var cipher=Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode,key,new GCMParameterSpec(128,iv));
    cipher.updateAAD((id+":"+scope).getBytes(StandardCharsets.UTF_8));
    return cipher;
  }

  byte[] seal(String scope,String plaintext){
    byte[] iv=new byte[12];
    random.nextBytes(iv);
    try {
      byte[] data=cipher(Cipher.ENCRYPT_MODE,active,iv,scope).doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
      return ByteBuffer.allocate(iv.length+data.length).put(iv).put(data).array();
    } catch(GeneralSecurityException e){
      throw new ApiException(503,"twin_seal_failed","无法保护数据，本次写入已取消。");
    }
  }

  String open(String scope,String keyId,byte[] sealed){
    try {
      if(sealed==null||sealed.length<28)throw new GeneralSecurityException();
      var decrypt=cipher(Cipher.DECRYPT_MODE,keyId,Arrays.copyOf(sealed,12),scope);
      return new String(decrypt.doFinal(sealed,12,sealed.length-12),StandardCharsets.UTF_8);
    } catch(GeneralSecurityException e){
      throw new ApiException(503,"twin_integrity_failed","数据校验失败，已停止读取。");
    }
  }

  static boolean privileged(Auth.User user,Map<String,Object> membership){
    return user.admin() || ("owner".equals(user.projectRole((String)membership.get("role")))
        && "delivery_manager".equals(user.role()));
  }

  // Only known categorical states and geometric channels may pass through a restricted view.
  static JsonNode projectPoints(JsonNode points,boolean full){
    if(full)return points;
    for(var point:points){
      var value=point.path("value");
      boolean safe=switch(point.path("kind").asText()){
        case "state" -> STATES.contains(value.asText());
        case "visible" -> value.isBoolean();
        case "position","rotation" -> value.isArray();
        default -> false;
      };
      if(!safe)((ObjectNode)point).put("value","已脱敏").put("masked",true);
    }
    return points;
  }

  static String maskNumber(String number){
    int n=number.codePointCount(0,number.length());
    return n<7 ? "****" : "****"+number.substring(number.offsetByCodePoints(0,n-4));
  }
}
