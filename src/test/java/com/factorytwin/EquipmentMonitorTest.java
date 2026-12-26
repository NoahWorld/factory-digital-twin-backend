package com.factorytwin;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class EquipmentMonitorTest {
  private ObjectNode tile(int x) {
    return Json.obj("x",x,"y",0,"w",4,"h",3,"kind","trend","color","#ccddff","max",100,
        "animated",true,"key","cycleTime","label","节拍","unit","s");
  }

  @Test void panelBoundsAndOverlap() {
    var items = Json.M.createArrayNode().add(tile(0)).add(tile(4));
    EquipmentLibrary.fields(items,true);
    items.add(tile(7));
    assertThrows(ApiException.class,()->EquipmentLibrary.fields(items,true));
    items.remove(2);
    items.add(tile(10));
    assertThrows(ApiException.class,()->EquipmentLibrary.fields(items,true));
  }

  @Test void productKeysAndBoundTypes() {
    var field = Json.obj("key","cycleTime","label","节拍","unit","s","type","number");
    var attributes = Json.M.createArrayNode().add(field);
    var items = Json.M.createArrayNode().add(tile(0));
    EquipmentLibrary.fields(attributes,false);
    EquipmentLibrary.compatible(attributes,items);
    field.put("type","boolean");
    assertThrows(ApiException.class,()->EquipmentLibrary.compatible(attributes,items));
    field.put("key","speed").put("type","number");
    assertThrows(ApiException.class,()->EquipmentLibrary.compatible(attributes,items));
    attributes.add(field);
    assertThrows(ApiException.class,()->EquipmentLibrary.fields(attributes,false));
  }

  @Test void snapshotsUseRealObjectIdsAndUniqueTypedChannels() {
    var frames = Json.M.createArrayNode().add(Json.obj("id","f","objects",List.of(Json.obj("id","o"))));
    var point = Json.obj("frameId","f","objectId","o","kind","position","value",List.of(1,2,3));
    var points = Json.M.createArrayNode().add(point);
    PlantMonitor.validate(frames,points);
    point.put("quality","corrupt");
    assertThrows(ApiException.class,()->PlantMonitor.validate(frames,points));
    point.put("quality","bad");
    points.add(point.deepCopy());
    assertThrows(ApiException.class,()->PlantMonitor.validate(frames,points));
    points.remove(1);
    point.put("kind","rotation");
    assertThrows(ApiException.class,()->PlantMonitor.validate(frames,points));
    point.put("kind","position").put("objectId","other");
    assertThrows(ApiException.class,()->PlantMonitor.validate(frames,points));
  }

  @Test void samplingTimesHaveMillisecondPrecision() {
    assertEquals(PlantMonitor.time("2026-12-26T00:00:00.123Z"),PlantMonitor.time("2026-12-26T08:00:00.123+08:00"));
    assertThrows(ApiException.class,()->PlantMonitor.time("2026-12-26T00:00:00.1234Z"));
    assertThrows(ApiException.class,()->PlantMonitor.time("2026-12-26"));
  }
}
