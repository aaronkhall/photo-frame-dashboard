package com.wesbos.homehq;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import java.io.IOException;
import java.util.Calendar;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Opt-in backlight schedule that follows the sun, for frames with a root-writable backlight file.
 * Android's own brightness floor is too bright for a bedroom or a dark hallway (75 of 255 on the
 * A33 102K/112K), so this writes the sunxi display driver's backlight directly through the
 * frame's setuid su.
 *
 * Night and astronomical twilight are OFF, nautical twilight is DIM, civil twilight and day are
 * ON. Each boundary is rounded to the nearest 15 minutes. The sun times are computed on the frame
 * (NOAA's approximation, within a minute or two), so it needs no network and no clock service.
 *
 * While the panel is OFF or DIM, a touch steps it up one level and is not passed to the page.
 * The step lasts until the hold time has passed since the last touch, then the panel drops back
 * to the schedule on the dot.
 *
 *   adb shell am start -n com.wesbos.homehq/.MainActivity --ez backlight_schedule true \
 *       --ef backlight_lat -27.47 --ef backlight_lon 153.03
 * Optional: --ei backlight_dim 25 --ei backlight_on 204 --ei backlight_hold_sec 600
 * --ez backlight_schedule false turns it off and puts the backlight back at the ON level.
 */
final class BacklightSchedule {
  static final String PREF_ENABLED = "backlight_schedule";
  static final String PREF_LAT = "backlight_lat";
  static final String PREF_LON = "backlight_lon";
  static final String PREF_DIM = "backlight_dim";
  static final String PREF_ON = "backlight_on";
  static final String PREF_HOLD_SEC = "backlight_hold_sec";
  static final int DEFAULT_HOLD_SEC = 600;
  static final String BACKLIGHT_FILE = "/sys/class/disp/disp/attr/lcdbl";

  static final int OFF = 0, DIM = 1, ON = 2;
  // Sun altitudes that bound the phases: nautical twilight starts at -12, civil at -6.
  static final double NAUTICAL_DEG = -12, CIVIL_DEG = -6;
  static final long ROUND_MS = 15 * 60 * 1000;
  static final long TICK_MS = 30 * 1000;
  // Android rewrites the backlight whenever its own brightness changes, so the level is
  // re-asserted now and then even when the phase has not moved.
  static final long REASSERT_MS = 10 * 60 * 1000;

  private final SharedPreferences prefs;
  private final Handler handler;
  private final ExecutorService writer = Executors.newSingleThreadExecutor();
  private int applied = -1;
  private long appliedAt;
  private int bumped = -1;
  private long bumpUntil;
  private boolean swallowing;

  // Drops a tap's step back to the schedule as soon as its hold runs out, not at the next tick.
  private final Runnable expire = new Runnable() {
    @Override
    public void run() {
      apply(true);
    }
  };

  private final Runnable tick = new Runnable() {
    @Override
    public void run() {
      apply(false);
      handler.postDelayed(this, TICK_MS);
    }
  };

  BacklightSchedule(SharedPreferences prefs, Handler handler) {
    this.prefs = prefs;
    this.handler = handler;
  }

  /** Saves any backlight extras, then starts or stops the schedule to match. */
  void applyFlags(Intent intent) {
    if (intent != null) {
      SharedPreferences.Editor e = prefs.edit();
      if (intent.hasExtra(PREF_ENABLED)) e.putBoolean(PREF_ENABLED, intent.getBooleanExtra(PREF_ENABLED, false));
      if (intent.hasExtra(PREF_LAT)) e.putFloat(PREF_LAT, intent.getFloatExtra(PREF_LAT, 0));
      if (intent.hasExtra(PREF_LON)) e.putFloat(PREF_LON, intent.getFloatExtra(PREF_LON, 0));
      if (intent.hasExtra(PREF_DIM)) e.putInt(PREF_DIM, clamp(intent.getIntExtra(PREF_DIM, 25)));
      if (intent.hasExtra(PREF_ON)) e.putInt(PREF_ON, clamp(intent.getIntExtra(PREF_ON, 204)));
      if (intent.hasExtra(PREF_HOLD_SEC)) e.putInt(PREF_HOLD_SEC, Math.max(5, intent.getIntExtra(PREF_HOLD_SEC, DEFAULT_HOLD_SEC)));
      e.apply();
    }
    handler.removeCallbacks(tick);
    handler.removeCallbacks(expire);
    if (enabled()) {
      Log.i(MainActivity.TAG, "Backlight schedule on");
      applied = -1; // write once now, whatever was last written
      handler.post(tick);
    } else if (intent != null && intent.hasExtra(PREF_ENABLED)) {
      Log.i(MainActivity.TAG, "Backlight schedule off");
      bumped = -1;
      write(prefs.getInt(PREF_ON, 204));
      applied = -1;
    }
  }

  void stop() {
    handler.removeCallbacks(tick);
    handler.removeCallbacks(expire);
    writer.shutdown();
  }

  /**
   * True when the touch was used to brighten the panel and must not reach the page. The whole
   * gesture is swallowed, so a tap in the dark never presses whatever is under the finger.
   */
  boolean consumeTouch(MotionEvent e) {
    if (!enabled()) return false;
    int action = e.getActionMasked();
    if (swallowing) {
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) swallowing = false;
      return true;
    }
    if (action != MotionEvent.ACTION_DOWN) return false;
    long hold = prefs.getInt(PREF_HOLD_SEC, DEFAULT_HOLD_SEC) * 1000L;
    int current = effectiveLevel();
    if (current == ON) {
      // Already bright from an earlier tap: keep it that way while someone is using it.
      if (bumped == ON) extend(hold);
      return false;
    }
    bumped = current + 1;
    extend(hold);
    swallowing = true;
    apply(true);
    return true;
  }

  private void extend(long hold) {
    bumpUntil = SystemClock.elapsedRealtime() + hold;
    handler.removeCallbacks(expire);
    handler.postDelayed(expire, hold + 50);
  }

  private boolean enabled() {
    return prefs.getBoolean(PREF_ENABLED, false) && prefs.contains(PREF_LAT) && prefs.contains(PREF_LON);
  }

  private int effectiveLevel() {
    int scheduled = phaseAt(System.currentTimeMillis(), prefs.getFloat(PREF_LAT, 0),
        prefs.getFloat(PREF_LON, 0), TimeZone.getDefault());
    if (bumped >= 0 && SystemClock.elapsedRealtime() < bumpUntil) return Math.max(scheduled, bumped);
    bumped = -1;
    return scheduled;
  }

  private void apply(boolean force) {
    int level = effectiveLevel();
    long now = SystemClock.elapsedRealtime();
    if (!force && level == applied && now - appliedAt < REASSERT_MS) return;
    if (level != applied) Log.i(MainActivity.TAG, "Backlight " + new String[] {"off", "dim", "on"}[level]);
    applied = level;
    appliedAt = now;
    write(level == OFF ? 0 : level == DIM ? prefs.getInt(PREF_DIM, 25) : prefs.getInt(PREF_ON, 204));
  }

  /** Writes the backlight off the main thread. Tries the A33 su syntax, then the common one. */
  private void write(final int value) {
    if (writer.isShutdown()) return;
    writer.execute(new Runnable() {
      @Override
      public void run() {
        String cmd = "echo " + value + " > " + BACKLIGHT_FILE;
        if (exec(new String[] {"su", "0", "sh", "-c", cmd}) == 0) return;
        if (exec(new String[] {"su", "-c", cmd}) != 0) Log.w(MainActivity.TAG, "Could not write the backlight");
      }
    });
  }

  private static int exec(String[] argv) {
    Process p = null;
    try {
      p = Runtime.getRuntime().exec(argv);
      long deadline = SystemClock.elapsedRealtime() + 3000;
      while (true) {
        try {
          return p.exitValue();
        } catch (IllegalThreadStateException running) {
          if (SystemClock.elapsedRealtime() >= deadline) return -1;
          Thread.sleep(50);
        }
      }
    } catch (IOException e) {
      return -1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return -1;
    } finally {
      if (p != null) p.destroy();
    }
  }

  private static int clamp(int v) {
    return Math.max(0, Math.min(255, v));
  }

  // ── Sun ───────────────────────────────────────────────────────────────────

  /** The scheduled level at an instant, from that local day's rounded twilight boundaries. */
  static int phaseAt(long millis, double lat, double lon, TimeZone tz) {
    Calendar c = Calendar.getInstance(tz);
    c.setTimeInMillis(millis);
    int y = c.get(Calendar.YEAR), m = c.get(Calendar.MONTH) + 1, d = c.get(Calendar.DAY_OF_MONTH);
    if (aboveDuring(millis, y, m, d, lat, lon, CIVIL_DEG)) return ON;
    if (aboveDuring(millis, y, m, d, lat, lon, NAUTICAL_DEG)) return DIM;
    return OFF;
  }

  /** Whether the sun is above the altitude at this instant, by that day's rounded crossings. */
  private static boolean aboveDuring(long millis, int y, int m, int d, double lat, double lon, double alt) {
    long[] times = crossings(y, m, d, lat, lon, alt);
    if (times == null) return polarAbove(y, m, d, lat, alt);
    return millis >= times[0] && millis < times[1];
  }

  /**
   * UTC millis of the morning and evening crossings of the altitude on a calendar date, rounded to
   * the nearest 15 minutes, or null when the sun stays above or below it all day.
   */
  static long[] crossings(int y, int m, int d, double lat, double lon, double alt) {
    double cosH = cosHourAngle(y, m, d, lat, alt);
    if (cosH > 1 || cosH < -1) return null;
    double h = Math.toDegrees(Math.acos(cosH));
    double noonMin = 720 - 4 * lon - equationOfTime(y, m, d);
    Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    utc.clear();
    utc.set(y, m - 1, d);
    long midnight = utc.getTimeInMillis();
    // Solar noon in UTC can fall on the previous or next UTC date for far-east and far-west
    // longitudes; working from that date's UTC midnight keeps the minutes continuous.
    long rise = midnight + Math.round((noonMin - 4 * h) * 60000);
    long set = midnight + Math.round((noonMin + 4 * h) * 60000);
    return new long[] {round(rise), round(set)};
  }

  private static boolean polarAbove(int y, int m, int d, double lat, double alt) {
    return cosHourAngle(y, m, d, lat, alt) < -1;
  }

  private static double cosHourAngle(int y, int m, int d, double lat, double alt) {
    double decl = declination(y, m, d);
    double la = Math.toRadians(lat);
    return (Math.sin(Math.toRadians(alt)) - Math.sin(la) * Math.sin(decl)) / (Math.cos(la) * Math.cos(decl));
  }

  private static long round(long millis) {
    return Math.round(millis / (double) ROUND_MS) * ROUND_MS;
  }

  /** NOAA fractional year at local noon, in radians. */
  private static double gamma(int y, int m, int d) {
    Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    c.clear();
    c.set(y, m - 1, d);
    int days = c.getActualMaximum(Calendar.DAY_OF_YEAR);
    return 2 * Math.PI / days * (c.get(Calendar.DAY_OF_YEAR) - 1);
  }

  private static double equationOfTime(int y, int m, int d) {
    double g = gamma(y, m, d);
    return 229.18 * (0.000075 + 0.001868 * Math.cos(g) - 0.032077 * Math.sin(g)
        - 0.014615 * Math.cos(2 * g) - 0.040849 * Math.sin(2 * g));
  }

  private static double declination(int y, int m, int d) {
    double g = gamma(y, m, d);
    return 0.006918 - 0.399912 * Math.cos(g) + 0.070257 * Math.sin(g) - 0.006758 * Math.cos(2 * g)
        + 0.000907 * Math.sin(2 * g) - 0.002697 * Math.cos(3 * g) + 0.00148 * Math.sin(3 * g);
  }
}
