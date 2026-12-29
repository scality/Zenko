/*
 * Copyright 2008-present MongoDB, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mongodb.kafka.connect.util;

/** Test helpers for temporarily changing system properties. */
public final class SystemProperties {

  /**
   * Sets {@code name} to {@code value} for the duration of {@code action}, then restores the
   * previous value (or clears the property if it was not set before).
   */
  public static void with(final String name, final String value, final Runnable action) {
    String previous = System.getProperty(name);
    System.setProperty(name, value);
    try {
      action.run();
    } finally {
      if (previous == null) {
        System.clearProperty(name);
      } else {
        System.setProperty(name, previous);
      }
    }
  }

  private SystemProperties() {}
}
