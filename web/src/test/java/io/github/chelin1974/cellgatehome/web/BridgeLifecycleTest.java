package io.github.chelin1974.cellgatehome.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.chelin1974.cellgatehome.CellGateConfig;
import io.github.chelin1974.cellgatehome.CellGateHomeBridge;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;

class BridgeLifecycleTest {

  @Test
  @DisplayName("a dead advertisement marks liveness BROKEN and then exits, so any supervisor restarts it")
  void deadAdvertisementExits() throws Exception {
    final var dir = Files.createTempDirectory("cellgate-lifecycle-test");
    final var file = dir.resolve("cellgate.config.json");
    Files.writeString(file, "{ \"email\": \"you@example.com\", \"password\": \"secret\" }");
    final var bridge = new CellGateHomeBridge(CellGateConfig.load(file));

    final var events = new ArrayList<Object>();
    final var status = new BridgeStatus();
    final var lifecycle = new BridgeLifecycle(bridge, status, events::add);
    final var exits = new ArrayList<Integer>();
    lifecycle.exit = exits::add;

    lifecycle.advertisementDead("JmDNS gave up");

    assertEquals(1, events.size());
    final var event = (AvailabilityChangeEvent<?>) events.get(0);
    assertEquals(LivenessState.BROKEN, event.getState());
    assertTrue(status.advertisementFailure().orElseThrow().contains("JmDNS gave up"));
    assertEquals(List.of(70), exits);
  }
}
