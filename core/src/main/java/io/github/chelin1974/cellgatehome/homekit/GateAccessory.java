package io.github.chelin1974.cellgatehome.homekit;

import io.github.hapjava.accessories.GarageDoorOpenerAccessory;
import io.github.hapjava.characteristics.HomekitCharacteristicChangeCallback;
import io.github.hapjava.characteristics.impl.garagedoor.CurrentDoorStateEnum;
import io.github.hapjava.characteristics.impl.garagedoor.TargetDoorStateEnum;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A CellGate gate, as a HomeKit garage-door accessory (the closest HomeKit type for a gate).
 *
 * <ul>
 *   <li><b>Open/Closed</b> comes from the unit's gate-status input when it has one; while a
 *       trigger is in flight the accessory shows an optimistic "opening" so Home reacts at once.
 *   <li>A gate only <b>opens</b> on command. CellGate decides when it closes (its own timer, or
 *       a close command from the keypad or app), so a "close" from Home is treated as a no-op
 *       and the tile snaps back.
 * </ul>
 *
 * <p>Reads never block: the state is whatever the last poll put here.
 */
public final class GateAccessory implements GarageDoorOpenerAccessory {

  private static final Logger log = LoggerFactory.getLogger(GateAccessory.class);

  /** How long Home shows "opening" before the next poll's real state takes over. */
  static final Duration OPTIMISTIC_WINDOW = Duration.ofSeconds(30);

  /** Opens the gate; the implementation calls CellGate. */
  @FunctionalInterface
  public interface Trigger {
    void open() throws Exception;
  }

  private final int id;
  private final String name;
  private final String serial;
  private final String firmware;
  private final Trigger trigger;
  private final ScheduledExecutorService scheduler;

  private final AtomicReference<HomekitCharacteristicChangeCallback> onCurrent = new AtomicReference<>();
  private final AtomicReference<HomekitCharacteristicChangeCallback> onTarget = new AtomicReference<>();

  /** Null until the first reading; true means open. */
  private volatile Boolean open;
  private volatile boolean optimisticOpening;
  private volatile Instant optimisticUntil = Instant.EPOCH;

  /**
   * How long to go on reporting open after a trigger, for a gate with no position sensor.
   * {@link Duration#ZERO} turns it off.
   */
  private final Duration assumeOpenFor;

  private volatile Instant assumedOpenUntil = Instant.EPOCH;
  private volatile Instant assumedOpenSince = Instant.EPOCH;

  public GateAccessory(final int id, final String name, final String serial, final String firmware, final Trigger trigger,
      final ScheduledExecutorService scheduler) {
    this(id, name, serial, firmware, trigger, scheduler, Duration.ZERO);
  }

  public GateAccessory(final int id, final String name, final String serial, final String firmware, final Trigger trigger,
      final ScheduledExecutorService scheduler, final Duration assumeOpenFor) {
    this.id = id;
    this.name = name;
    this.serial = serial;
    this.firmware = firmware == null ? "1.0.0" : firmware;
    this.trigger = trigger;
    this.scheduler = scheduler;
    this.assumeOpenFor =
        assumeOpenFor == null || assumeOpenFor.isNegative() ? Duration.ZERO : assumeOpenFor;
  }

  /** Feeds in a freshly polled state. Null means "not reported"; fires HomeKit on a change. */
  public void updateOpen(final Boolean nowOpen) {
    final var was = open;
    open = nowOpen;
    if (nowOpen != null && optimisticOpening && nowOpen) {
      optimisticOpening = false; // the gate really opened; stop faking it
    }
    if (!java.util.Objects.equals(was, nowOpen)) {
      fire(onCurrent);
      fire(onTarget);
    }
  }

  /**
   * Whether anything is known about this gate's position - measured, or assumed from a
   * trigger we sent.
   */
  public boolean hasReading() {
    return open != null || withinAssumedWindow();
  }

  /**
   * The gate's position: the sensor's reading where there is one, otherwise open while an
   * assumed window from a trigger is still running, otherwise null for unknown.
   *
   * <p>A measured reading always wins. The assumption only fills the gap left by hardware
   * that reports no position at all, where the alternative is discarding the one thing the
   * bridge does know - that it just opened the gate - and showing Unknown through the whole
   * opening.
   */
  public Boolean isOpen() {
    if (open != null) {
      return open;
    }
    return withinAssumedWindow() ? Boolean.TRUE : null;
  }

  /**
   * True when {@link #isOpen()} is reporting a commanded state rather than a measured one, so
   * the dashboard can say which it is instead of implying the gate was sensed.
   */
  public boolean isAssumed() {
    return open == null && withinAssumedWindow();
  }

  private boolean withinAssumedWindow() {
    return Instant.now().isBefore(assumedOpenUntil);
  }

  /**
   * Assumes the gate open from {@code since} until {@code until}: something opened it - this
   * bridge, a keypad code, the app, a hold-open schedule - and nothing measures where it is.
   *
   * <p>Only ever lengthens the current window, so a short opening seen late cannot cut short a
   * hold that is still running. A measured reading still wins over all of it.
   *
   * @return true when the gate was not assumed open before and now is
   */
  public synchronized boolean assumeOpen(final Instant since, final Instant until) {
    if (!until.isAfter(assumedOpenUntil)) {
      return false;
    }
    final var was = withinAssumedWindow();
    assumedOpenSince = since;
    assumedOpenUntil = until;
    final var delay = Duration.between(Instant.now(), until).toMillis();
    if (delay <= 0) {
      return false; // already over by the time it was heard about
    }
    if (!was) {
      fire(onCurrent);
      fire(onTarget);
    }
    // Fire again when the assumption lapses, or Home would sit on a stale "open" until
    // something else happened to prod it.
    scheduler.schedule(() -> {
      fire(onCurrent);
      fire(onTarget);
    }, delay + 500, TimeUnit.MILLISECONDS);
    return !was;
  }

  /**
   * Ends the assumed-open window because the gate was told to close at {@code at}.
   *
   * <p>Ignored for an opening that began after {@code at}, so a close command read late from
   * the activity log cannot cancel an opening that came after it.
   */
  public synchronized void endAssumedOpen(final Instant at) {
    if (at.isBefore(assumedOpenSince) || !withinAssumedWindow()) {
      return;
    }
    assumedOpenUntil = Instant.EPOCH;
    fire(onCurrent);
    fire(onTarget);
  }

  // ------------------------------------------------------------- door state

  @Override
  public CompletableFuture<CurrentDoorStateEnum> getCurrentDoorState() {
    if (optimisticOpening && Instant.now().isBefore(optimisticUntil)) {
      return CompletableFuture.completedFuture(CurrentDoorStateEnum.OPENING);
    }
    // isOpen(), not the raw field, so an assumed open shows as open here too - otherwise Home
    // snapped back to closed the moment the "opening" window ended, on a gate that had in
    // fact just opened.
    final var o = isOpen();
    // Unknown state reads as closed: HomeKit has no "unknown", and closed is the safe default.
    return CompletableFuture.completedFuture(
        Boolean.TRUE.equals(o) ? CurrentDoorStateEnum.OPEN : CurrentDoorStateEnum.CLOSED);
  }

  @Override
  public CompletableFuture<TargetDoorStateEnum> getTargetDoorState() {
    if (optimisticOpening && Instant.now().isBefore(optimisticUntil)) {
      return CompletableFuture.completedFuture(TargetDoorStateEnum.OPEN);
    }
    return CompletableFuture.completedFuture(
        Boolean.TRUE.equals(isOpen()) ? TargetDoorStateEnum.OPEN : TargetDoorStateEnum.CLOSED);
  }

  @Override
  public CompletableFuture<Void> setTargetDoorState(final TargetDoorStateEnum state) {
    if (state == TargetDoorStateEnum.CLOSED) {
      // CellGate controls closing, not us. Snap the tile back to where the gate actually is.
      log.info("ignored a request to close \"{}\": the gate closes on its own.", name);
      snapBack();
      return CompletableFuture.completedFuture(null);
    }
    open();
    return CompletableFuture.completedFuture(null);
  }

  /** Opens the gate and shows "opening" at once; used by Home and the dashboard. */
  public void open() {
    log.info("opening gate \"{}\"", name);
    optimisticOpening = true;
    optimisticUntil = Instant.now().plus(OPTIMISTIC_WINDOW);
    fire(onCurrent);
    fire(onTarget);
    try {
      trigger.open();
    } catch (Exception e) {
      log.warn("could not open \"{}\": {}", name, e.getMessage());
      optimisticOpening = false;
      assumedOpenUntil = Instant.EPOCH; // nothing was opened, so assume nothing
      snapBack();
      return;
    }
    // The gate is open now. On hardware that reports a position the next poll says so and
    // that wins; on hardware that never does, this is the only thing that will.
    if (!assumeOpenFor.isZero()) {
      final Instant now = Instant.now();
      assumeOpen(now, now.plus(assumeOpenFor));
    }
    // When the window ends, fall back to the real polled state.
    scheduler.schedule(() -> {
      optimisticOpening = false;
      fire(onCurrent);
      fire(onTarget);
    }, OPTIMISTIC_WINDOW.toMillis() + 500, TimeUnit.MILLISECONDS);
  }

  private void snapBack() {
    scheduler.schedule(() -> {
      fire(onCurrent);
      fire(onTarget);
    }, 500, TimeUnit.MILLISECONDS);
  }

  @Override
  public CompletableFuture<Boolean> getObstructionDetected() {
    return CompletableFuture.completedFuture(false);
  }

  @Override
  public void subscribeCurrentDoorState(final HomekitCharacteristicChangeCallback callback) {
    onCurrent.set(callback);
  }

  @Override
  public void unsubscribeCurrentDoorState() {
    onCurrent.set(null);
  }

  @Override
  public void subscribeTargetDoorState(final HomekitCharacteristicChangeCallback callback) {
    onTarget.set(callback);
  }

  @Override
  public void unsubscribeTargetDoorState() {
    onTarget.set(null);
  }

  @Override
  public void subscribeObstructionDetected(final HomekitCharacteristicChangeCallback callback) {
    // Never changes.
  }

  @Override
  public void unsubscribeObstructionDetected() {
    // Never subscribed.
  }

  // --------------------------------------------------------------- identity

  @Override
  public int getId() {
    return id;
  }

  @Override
  public CompletableFuture<String> getName() {
    return CompletableFuture.completedFuture(name);
  }

  @Override
  public void identify() {
    // A gate has nothing to flash.
  }

  @Override
  public CompletableFuture<String> getSerialNumber() {
    return CompletableFuture.completedFuture(serial);
  }

  @Override
  public CompletableFuture<String> getModel() {
    return CompletableFuture.completedFuture("CellGate Watchman");
  }

  @Override
  public CompletableFuture<String> getManufacturer() {
    return CompletableFuture.completedFuture("CellGate");
  }

  @Override
  public CompletableFuture<String> getFirmwareRevision() {
    return CompletableFuture.completedFuture(HomeKitNames.firmware(firmware));
  }

  private static void fire(final AtomicReference<HomekitCharacteristicChangeCallback> ref) {
    final var cb = ref.get();
    if (cb != null) {
      cb.changed();
    }
  }
}
