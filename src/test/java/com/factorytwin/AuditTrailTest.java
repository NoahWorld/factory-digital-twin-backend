package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

class AuditTrailTest {
  @Test void everyEndpointDeclaresAnAuditRemark() throws Exception {
    var scanner=new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
    int count=0;
    for (var bean:scanner.findCandidateComponents("com.factorytwin")) {
      var type=Class.forName(bean.getBeanClassName(),false,getClass().getClassLoader());
      if (type.getEnclosingClass()!=null && type.getEnclosingClass().getName().endsWith("Test")) continue;
      for (var method:type.getDeclaredMethods()) {
        if (!AnnotatedElementUtils.hasAnnotation(method,RequestMapping.class)) continue;
        var remark=method.getAnnotation(AuditRemark.class);
        assertTrue(remark!=null && !remark.value().isBlank(),method.toString());
        count++;
      }
    }
    assertTrue(count>0);
  }

  @Test void detectsExportsAndReadOnlyPosts() {
    assertEquals("导出",AuditTrail.category("GET","/projects/{id}/export"));
    assertEquals("导出",AuditTrail.category("POST","/audit-events/client-exports"));
    assertEquals("查询",AuditTrail.category("POST","/datasets/{id}/query"));
    assertEquals("查询",AuditTrail.category("GET","/projects/{id}"));
    assertEquals("修改",AuditTrail.category("PATCH","/projects/{id}"));
    assertEquals("删除",AuditTrail.category("DELETE","/projects/{id}"));
    assertEquals("新增",AuditTrail.category("POST","/projects"));
  }

  @Test void deviceAuditRecordsOnlyValidatedOverrides() {
    var spec=new PlantRunSpec(Json.parse("""
        [{"id":"line1","controller":true,"objects":[{"id":"SMT01",
          "parameters":[{"key":"ProcTime","value":"10"},{"key":"Capacity","value":"4"}]}]}]
        """));
    var changes=Json.parse("""
        [{"frameId":"line1","objectId":"SMT01","key":"ProcTime","value":8}]
        """);
    spec.checkChanges("line1",changes);
    var audit=spec.parameterAudit(changes);
    assertEquals(1,audit.size());
    assertEquals(10,audit.at("/0/before").asDouble());
    assertEquals(8,audit.at("/0/after").asDouble());
    assertEquals("SMT01",audit.at("/0/device").asText());
    assertFalse(audit.toString().contains("Capacity"));
  }
}
