package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TwinProtectionTest {
  @TempDir Path dir;

  private String key(){
    byte[] b=new byte[32];
    new SecureRandom().nextBytes(b);
    return Base64.getEncoder().encodeToString(b);
  }

  TwinProtection load(String id,Map<String,String> keys)throws Exception{
    Path p=dir.resolve("ring.json");
    Files.writeString(p,Json.obj("active",id,"keys",keys).toString());
    return new TwinProtection(p.toString());
  }

  @Test void sealedFramesRejectModificationAndSwapsEvenAfterRotation()throws Exception{
    String v1=key();
    var old=load("v1",Map.of("v1",v1));
    var sealed=old.seal("machine:1","温度 218");
    assertFalse(Arrays.equals(sealed,old.seal("machine:1","温度 218")));
    var next=load("v2",Map.of("v1",v1,"v2",key()));
    assertEquals("温度 218",next.open("machine:1","v1",sealed));
    assertThrows(ApiException.class,()->next.open("machine:2","v1",sealed));
    assertThrows(ApiException.class,()->next.open("machine:1","v2",sealed));
    assertThrows(ApiException.class,()->next.open("machine:1","missing",sealed));
    sealed[13]^=1;
    assertThrows(ApiException.class,()->next.open("machine:1","v1",sealed));
    assertThrows(IllegalStateException.class,()->load("missing",Map.of("v1",v1)));
    assertThrows(IllegalStateException.class,()->load("v1",Map.of("v1","AAAA")));
    assertThrows(IllegalStateException.class,()->new TwinProtection("").requireKey("v1"));
  }

  @Test void onlyPermittedValuesSurviveProjection(){
    var points=Json.M.createArrayNode();
    for(String kind:List.of("count","display","variable","state","chart","unknown"))
      points.add(Json.obj("kind",kind,"value","lot-private"));
    points.add(Json.obj("kind","state","value","working"));
    points.add(Json.obj("kind","count","value",4592));
    var restricted=TwinProtection.projectPoints(points.deepCopy(),false);
    assertFalse(restricted.toString().contains("lot-private"));
    assertFalse(restricted.toString().contains("4592"));
    assertTrue(restricted.toString().contains("working"));
    assertEquals(4592,TwinProtection.projectPoints(points,true).get(7).path("value").asInt());
    assertEquals("****2401",TwinProtection.maskNumber("SMT-2401"));
    assertEquals("****",TwinProtection.maskNumber("A1"));
  }

  @Test void checksEffectiveRole(){
    for(String role:List.of("platform_admin","delivery_manager","guest_editor","viewer","workbench_editor")){
      var user=new Auth.User("u","t","","","",role,true,true);
      assertEquals(user.admin()||role.equals("delivery_manager"),TwinProtection.privileged(user,Map.of("role","owner")));
      assertEquals(user.admin(),TwinProtection.privileged(user,Map.of("role","viewer")));
    }
  }

  @Test void requiresVerifiedTransportInStrictMode(){
    assertTrue(TwinTransport.verifiedDatabase("jdbc:postgresql://db/project?sslmode=verify-full"));
    assertFalse(TwinTransport.verifiedDatabase("jdbc:postgresql://db/project?sslmode=require"));
    assertFalse(TwinTransport.verifiedDatabase("jdbc:postgresql://db/project?sslmode=verify-full&sslmode=disable"));
    for(String proto:List.of("http","ws","mqtt"))
      assertThrows(ApiException.class,()->TwinTransport.requireSecureSource(proto+"://plant",true));
    for(String proto:List.of("https","wss","mqtts"))
      TwinTransport.requireSecureSource(proto+"://plant",true);
  }
}
