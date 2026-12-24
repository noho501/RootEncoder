/*
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.pedro.library.util;

import com.pedro.common.TimeUtils;

/**
 * Created by pedro on 11/07/19.
 *
 * Adaptive bitrate controller with safe minBitrate floor, full-window congestion accumulation,
 * oldBitrate-based step scaling, cooldown, hysteresis, and duplicate-update suppression.
 */
public class BitrateAdapter {

  public interface Listener {
    void onBitrateAdapted(int bitrate);
  }

  interface Clock {
    long nowMs();
  }

  private static final int ABSOLUTE_MIN_BITRATE_BPS = 500_000;
  private static final int MAX_DEFAULT_MIN_BITRATE_BPS = 1_500_000;
  private static final int MIN_CHANGE_DELTA_BPS = 150_000;
  private static final int WINDOW_SAMPLES = 5;
  private static final int CONGESTION_SAMPLES_TO_DROP = 2;
  private static final int CLEAN_WINDOWS_TO_RECOVER = 2;
  private static final long DROP_COOLDOWN_MS = 5_000L;
  private static final long RECOVER_COOLDOWN_MS = 10_000L;

  private int maxBitrate;
  private int minBitrate = ABSOLUTE_MIN_BITRATE_BPS;
  private int oldBitrate;
  private long bitrateSum;
  private int validSamples;
  private int cont;
  private int congestionCount;
  private int cleanWindows;
  private long lastChangeAtMs;
  private final Listener listener;
  private final Clock clock;
  private float decreaseRange = 0.8f;  // -20% based on oldBitrate
  private float increaseRange = 1.12f; // +12% based on oldBitrate

  public BitrateAdapter(Listener listener) {
    this(listener, TimeUtils::getCurrentTimeMillis);
  }

  BitrateAdapter(Listener listener, Clock clock) {
    this.listener = listener;
    this.clock = clock;
    reset();
  }

  public synchronized void setMaxBitrate(int bitrate) {
    int safeMax = Math.max(bitrate, ABSOLUTE_MIN_BITRATE_BPS);
    int quarterMax = Math.round(safeMax * 0.25f);
    this.maxBitrate = safeMax;
    this.minBitrate = Math.min(
        safeMax,
        Math.max(ABSOLUTE_MIN_BITRATE_BPS, Math.min(MAX_DEFAULT_MIN_BITRATE_BPS, quarterMax))
    );
    this.oldBitrate = safeMax;
    this.cleanWindows = 0;
    this.lastChangeAtMs = clock.nowMs();
    reset();
  }

  public synchronized void setMinBitrate(int bitrate) {
    int safeMin = Math.max(bitrate, ABSOLUTE_MIN_BITRATE_BPS);
    this.minBitrate = (maxBitrate > 0) ? Math.min(safeMin, maxBitrate) : safeMin;
    if (oldBitrate > 0 && oldBitrate < this.minBitrate) {
      oldBitrate = this.minBitrate;
    }
  }

  public synchronized int getMinBitrate() {
    return minBitrate;
  }

  public synchronized int getCurrentBitrate() {
    return oldBitrate;
  }

  public synchronized void adaptBitrate(long actualBitrate) {
    boolean inferredCongestion = oldBitrate > 0
        && actualBitrate > 0
        && actualBitrate < (long) (oldBitrate * 0.70f);
    adaptBitrate(actualBitrate, inferredCongestion);
  }

  /**
   * Adapt bitrate on fly based on queue state across the entire sampling window.
   */
  public synchronized void adaptBitrate(long actualBitrate, boolean hasCongestion) {
    if (maxBitrate <= 0 || listener == null) return;

    if (actualBitrate > 0) {
      bitrateSum += actualBitrate;
      validSamples++;
    }
    if (hasCongestion) {
      congestionCount++;
    }

    cont++;
    if (cont >= WINDOW_SAMPLES) {
      int avgBitrate = (validSamples > 0) ? (int) (bitrateSum / validSamples) : 0;
      int newBitrate = computeNextBitrate(avgBitrate, congestionCount, validSamples);
      reset();
      if (newBitrate > 0 && newBitrate != oldBitrate) {
        oldBitrate = newBitrate;
        lastChangeAtMs = clock.nowMs();
        listener.onBitrateAdapted(oldBitrate);
      }
    }
  }

  private int computeNextBitrate(int avgBitrate, int windowCongestionCount, int windowValidSamples) {
    long now = clock.nowMs();
    long elapsed = now - lastChangeAtMs;

    if (windowCongestionCount >= CONGESTION_SAMPLES_TO_DROP) {
      cleanWindows = 0;
      if (elapsed < DROP_COOLDOWN_MS) return oldBitrate;

      int target = Math.max(minBitrate, Math.round(oldBitrate * decreaseRange));
      return filterSignificantChange(target);
    }

    if (windowValidSamples == 0 || avgBitrate <= 0) {
      cleanWindows = 0;
      return oldBitrate;
    }

    if (windowCongestionCount == 0 && oldBitrate < maxBitrate) {
      cleanWindows++;
      if (cleanWindows >= CLEAN_WINDOWS_TO_RECOVER && elapsed >= RECOVER_COOLDOWN_MS) {
        cleanWindows = 0;
        int target = Math.min(maxBitrate, Math.round(oldBitrate * increaseRange));
        return filterSignificantChange(target);
      }
    } else {
      cleanWindows = 0;
    }

    return oldBitrate;
  }

  private int filterSignificantChange(int proposed) {
    int clamped = Math.max(minBitrate, Math.min(maxBitrate, proposed));
    if (Math.abs(clamped - oldBitrate) < MIN_CHANGE_DELTA_BPS
        && clamped != minBitrate
        && clamped != maxBitrate) {
      return oldBitrate;
    }
    return clamped;
  }

  public synchronized void reset() {
    bitrateSum = 0;
    validSamples = 0;
    cont = 0;
    congestionCount = 0;
  }

  public float getDecreaseRange() {
    return decreaseRange;
  }

  /**
   * @param decreaseRange in percent. How many bitrate will be reduced based on oldBitrate.
   * valid values:
   * 0 to 100 not included
   */
  public void setDecreaseRange(float decreaseRange) {
    if (decreaseRange > 0f && decreaseRange < 100f) {
      this.decreaseRange = 1f - (decreaseRange / 100f);
    }
  }

  public float getIncreaseRange() {
    return increaseRange;
  }

  /**
   * @param increaseRange in percent. How many bitrate will be increment based on oldBitrate.
   * valid values:
   * 0 to 100 not included
   */
  public void setIncreaseRange(float increaseRange) {
    if (increaseRange > 0f && increaseRange < 100f) {
      this.increaseRange = 1f + (increaseRange / 100f);
    }
  }
}
