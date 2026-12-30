package com.factorytwin;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlantPlaybackContractTest {
  private final Contracts contracts = new Contracts();

  private void validate(ObjectNode props) {
    var node = Json.obj("id", "panel-1", "type", "plant-panel", "x", 0, "y", 0,
        "width", 560, "height", 96, "zIndex", 0, "resourceRefs", List.of(),
        "dataBindingRefs", List.of(), "props", props);
    contracts.validate("CanvasPatch", Json.obj("expectedRevision", 0,
        "upsertNodes", List.of(node), "deleteNodeIds", List.of()));
    contracts.canvasNode(node);
  }

  @Test
  void modelViewIsBoundedAndLocalToTheAnimation() {
    var props = Json.obj("panelId", "", "part", "animation", "ownerId", "parent");
    validate(props);
    var view = Json.obj("zoom", 500, "offsetX", -100, "offsetY", 100, "azimuth", -180, "elevation", 90);
    props.set("modelView", view);
    validate(props);
    props.set("modelView", Json.obj("zoom", 25));
    validate(props);
    for (var invalid : List.of(Json.obj("zoom", 0), Json.obj("zoom", 501), Json.obj("offsetX", -101),
        Json.obj("offsetY", 0.5), Json.obj("azimuth", 181), Json.obj("elevation", 0),
        Json.obj("zoom", "100"), Json.obj("other", true))) {
      props.set("modelView", invalid);
      assertThrows(ApiException.class, () -> validate(props));
    }
    assertThrows(ApiException.class, () -> validate(Json.obj("panelId", "p", "part", "clock",
        "ownerId", "", "modelView", view)));
    assertThrows(ApiException.class, () -> validate(Json.obj("panelId", "", "part", "trend",
        "ownerId", "parent", "modelView", view)));
  }

  @Test
  void playbackBelongsToTheClock() {
    var props = Json.obj("panelId", "demo", "part", "clock", "ownerId", "");
    validate(props);
    var playback = Json.obj("autoLoop", true, "speed", 0.5, "hideControls", true,
        "hideTools", true, "hideStatus", false, "transparent", true);
    props.set("playback", playback);
    validate(props);
    playback.put("speed", 240);
    validate(props);
    for (var part : List.of("trend", "animation"))
      assertThrows(ApiException.class, () -> validate(Json.obj("part", part, "panelId", "",
          "ownerId", "parent", "playback", playback)));
    for (var invalid : List.of(Json.obj("speed", 0), Json.obj("speed", "1"),
        Json.obj("transparent", 1), Json.obj("autoLoop", "true"), Json.obj("other", true))) {
      props.set("playback", invalid);
      assertThrows(ApiException.class, () -> validate(props));
    }
  }
}
