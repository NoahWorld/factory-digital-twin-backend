package com.factorytwin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Partition pending jobs without changing the shared database schema. A claim replaces
 * the queue stage with the normal processing stage and a fresh, private lease. */
@Component
final class PlantQueue {
  final String stage;
  final boolean sharedApi;

  PlantQueue(@Value("${twin.mode}") String mode, @Value("${TWIN_PLANT_QUEUE:}") String queueId) {
    sharedApi = "api".equals(mode);
    if ("online-api".equals(mode)) {
      if (queueId == null || !queueId.matches("[0-9a-f]{32}"))
        throw new IllegalStateException("The online client requires a dedicated local Plant queue.");
      stage = "queued-" + queueId;
    } else {
      stage = "queued";
    }
  }
}
