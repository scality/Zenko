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

import static java.lang.String.format;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.unmodifiableList;
import static java.util.Locale.ROOT;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.config.types.Password;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;

public final class ConnectionUriBlocklist {

  public static final String BLOCKED_OPTIONS_PROPERTY =
      "mongodb.kafka.connect.connection.uri.blocked.options";
  public static final String BLOCKED_OPTIONS_ENV_VAR =
      "MONGODB_KAFKA_CONNECT_CONNECTION_URI_BLOCKED_OPTIONS";
  public static final String BLOCKED_AUTH_MECHANISMS_PROPERTY =
      "mongodb.kafka.connect.connection.uri.blocked.auth.mechanisms";
  public static final String BLOCKED_AUTH_MECHANISMS_ENV_VAR =
      "MONGODB_KAFKA_CONNECT_CONNECTION_URI_BLOCKED_AUTH_MECHANISMS";

  private static final String CONNECTION_URI_CONFIG = "connection.uri";

  private static final String BLOCKED_AUTH_MECHANISM_PROBLEM =
      "The '%s' authentication mechanism is blocked by the '%s' Connect worker setting. An "
          + "administrator can remove it from that setting to allow it.";
  private static final String NEGOTIATED_AUTH_MECHANISM_PROBLEM =
      "The connection URI does not set an explicit authentication mechanism, so the driver "
          + "negotiates one of SCRAM-SHA-1 or SCRAM-SHA-256, but %s %s blocked by the '%s' Connect "
          + "worker setting. Set an explicit 'authMechanism' that the administrator allows, or an "
          + "administrator can change that setting to allow it.";

  /**
   * Mechanisms the driver can select when no explicit authentication mechanism is set: it
   * negotiates SCRAM-SHA-256 when the server advertises it, and falls back to SCRAM-SHA-1.
   */
  private static final List<String> NEGOTIABLE_MECHANISMS =
      unmodifiableList(asList("SCRAM-SHA-1", "SCRAM-SHA-256"));

  private static final String BLOCKED_OPTION_PROBLEM =
      "The %s connection URI option is blocked by the '%s' Connect worker setting. An "
          + "administrator can change that setting to allow it.";
  private static final String BLOCKED_OPTIONS_PROBLEM =
      "The %s connection URI options are blocked by the '%s' Connect worker setting. An "
          + "administrator can change that setting to allow them.";

  /**
   * A {@link ConfigDef.Validator} for {@code connection.uri} that rejects connection URIs
   * containing blocked options or authentication mechanisms. It runs both when the config is
   * instantiated (failing connector and task startup) and during {@code validate()} (reporting the
   * problem as a configuration error).
   */
  public static Validators.ValidatorWithOperators connectionUriValidator() {
    return Validators.withPasswordDef(
        "Connection uri must not contain blocked options or authentication mechanisms",
        (name, value) -> validateConnectionStringOptions(name, (String) value));
  }

  public static void validateConnectionStringOptions(
      final String configName, final String connectionString) {
    List<String> problems = findProblems(connectionString, blockedOptions());
    if (!problems.isEmpty()) {
      throw new ConnectConfigException(configName, Password.HIDDEN, String.join(" ", problems));
    }
  }

  /**
   * Rejects credentials whose authentication mechanism is blocked, whatever their source: a
   * credential from the connection URI is already rejected by the {@link ConfigDef.Validator}
   * above, but a custom credential provider supplied by a connector author can still set a
   * mechanism. Call it on the fully built {@link MongoClientSettings}, right before creating a
   * client.
   *
   * <p>A credential without an explicit mechanism means the driver negotiates one (SCRAM-SHA-1 or
   * SCRAM-SHA-256 on modern servers), so when the blocklist names a negotiable mechanism, such
   * credentials are rejected unless the URI sets an explicit {@code authMechanism}.
   */
  public static void validateCredentialMechanism(final MongoClientSettings settings) {
    MongoCredential credential = settings.getCredential();
    if (credential == null) {
      return;
    }
    String mechanism = credential.getMechanism();
    if (mechanism == null) {
      validateNegotiatedMechanism();
      return;
    }
    String normalisedMechanism = mechanism.trim().toUpperCase(ROOT);
    for (String blockedMechanism : blockedAuthMechanisms()) {
      if (blockedMechanism.trim().toUpperCase(ROOT).equals(normalisedMechanism)) {
        throw new ConfigException(
            format(BLOCKED_AUTH_MECHANISM_PROBLEM, mechanism, BLOCKED_AUTH_MECHANISMS_PROPERTY));
      }
    }
  }

  private static void validateNegotiatedMechanism() {
    List<String> blockedNegotiable = new ArrayList<>();
    for (String negotiableMechanism : NEGOTIABLE_MECHANISMS) {
      for (String blockedMechanism : blockedAuthMechanisms()) {
        if (blockedMechanism.trim().toUpperCase(ROOT).equals(negotiableMechanism)) {
          blockedNegotiable.add(negotiableMechanism);
          break;
        }
      }
    }
    if (!blockedNegotiable.isEmpty()) {
      throw new ConfigException(
          format(
              NEGOTIATED_AUTH_MECHANISM_PROBLEM,
              joinOptions(new LinkedHashSet<>(blockedNegotiable)),
              blockedNegotiable.size() == 1 ? "is" : "are",
              BLOCKED_AUTH_MECHANISMS_PROPERTY));
    }
  }

  static List<String> blockedOptions() {
    return parseBlocklist(setting(BLOCKED_OPTIONS_PROPERTY, BLOCKED_OPTIONS_ENV_VAR));
  }

  static List<String> blockedAuthMechanisms() {
    return parseBlocklist(
        setting(BLOCKED_AUTH_MECHANISMS_PROPERTY, BLOCKED_AUTH_MECHANISMS_ENV_VAR));
  }

  private static String setting(final String systemProperty, final String environmentVariable) {
    String value = System.getProperty(systemProperty);
    return value != null ? value : System.getenv(environmentVariable);
  }

  static List<String> parseBlocklist(final String listValue) {
    if (listValue == null) {
      return emptyList();
    }
    return Arrays.stream(listValue.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .collect(Collectors.toList());
  }

  private static List<String> findProblems(
      final String connectionString, final List<String> blocklist) {
    List<String> problems = new ArrayList<>();
    String authMechanismProblem = findBlockedAuthMechanismProblem(connectionString);
    if (authMechanismProblem != null) {
      problems.add(authMechanismProblem);
    }
    Set<String> blockedOptions = findBlockedOptions(connectionString, blocklist);
    if (!blockedOptions.isEmpty()) {
      problems.add(
          format(
              blockedOptions.size() == 1 ? BLOCKED_OPTION_PROBLEM : BLOCKED_OPTIONS_PROBLEM,
              joinOptions(blockedOptions),
              BLOCKED_OPTIONS_PROPERTY));
    }
    return problems;
  }

  private static String joinOptions(final Set<String> options) {
    List<String> quotedOptions =
        options.stream().map(o -> "'" + o + "'").collect(Collectors.toList());
    if (quotedOptions.size() == 1) {
      return quotedOptions.get(0);
    }
    return String.join(", ", quotedOptions.subList(0, quotedOptions.size() - 1))
        + " and "
        + quotedOptions.get(quotedOptions.size() - 1);
  }

  static String findBlockedAuthMechanismProblem(final String connectionString) {
    Set<String> blockedMechanisms =
        findBlockedAuthMechanisms(connectionString, blockedAuthMechanisms());
    return blockedMechanisms.isEmpty()
        ? null
        : format(
            BLOCKED_AUTH_MECHANISM_PROBLEM,
            blockedMechanisms.iterator().next(),
            BLOCKED_AUTH_MECHANISMS_PROPERTY);
  }

  static Set<String> findBlockedAuthMechanisms(
      final String connectionString, final List<String> blocklist) {
    Set<String> blockedMechanisms = new LinkedHashSet<>();
    if (blocklist.isEmpty() || connectionString == null) {
      return blockedMechanisms;
    }
    String authMechanism = getOption(connectionString, "authMechanism");
    if (authMechanism == null) {
      return blockedMechanisms;
    }
    String normalisedMechanism = authMechanism.trim().toUpperCase(ROOT);
    for (String blockedMechanism : blocklist) {
      if (blockedMechanism.trim().toUpperCase(ROOT).equals(normalisedMechanism)) {
        blockedMechanisms.add(normalisedMechanism);
        break;
      }
    }
    return blockedMechanisms;
  }

  static Set<String> findBlockedOptions(
      final String connectionString, final List<String> blocklist) {
    if (blocklist.isEmpty() || connectionString == null) {
      return new LinkedHashSet<>();
    }
    int queryStart = connectionString.indexOf('?');
    if (queryStart < 0) {
      return new LinkedHashSet<>();
    }
    Set<String> normalisedBlocklist = new HashSet<>();
    for (String blockedOption : blocklist) {
      String trimmed = blockedOption.trim();
      normalisedBlocklist.add(trimmed.toLowerCase(Locale.ROOT));
      normalisedBlocklist.add(trimmed.toLowerCase());
    }
    Set<String> blockedOptions = new LinkedHashSet<>();
    Set<String> seenOptions = new LinkedHashSet<>();
    for (String option : connectionString.substring(queryStart + 1).split("&|;")) {
      int valueStart = option.indexOf('=');
      String optionName = valueStart >= 0 ? option.substring(0, valueStart) : option;
      String rootName = optionName.toLowerCase(Locale.ROOT);
      String driverName = optionName.toLowerCase();
      if (!optionName.isEmpty()
          && (normalisedBlocklist.contains(rootName) || normalisedBlocklist.contains(driverName))
          && seenOptions.add(driverName)) {
        // Preserve the option name as written in the connection string for the error message
        blockedOptions.add(optionName);
      }
    }
    return blockedOptions;
  }

  static String getOption(final String connectionString, final String optionName) {
    int queryStart = connectionString.indexOf('?');
    if (queryStart < 0) {
      return null;
    }
    String lowerCaseOptionName = optionName.toLowerCase(ROOT);
    String value = null;
    for (String option : connectionString.substring(queryStart + 1).split("&|;")) {
      int valueStart = option.indexOf('=');
      String name = valueStart >= 0 ? option.substring(0, valueStart) : option;
      if (name.toLowerCase(ROOT).equals(lowerCaseOptionName)
          || name.toLowerCase().equals(lowerCaseOptionName)) {
        value = valueStart >= 0 ? decodeOptionValue(option.substring(valueStart + 1)) : "";
      }
    }
    return value;
  }

  /** Decodes option values the same way the driver does. */
  private static String decodeOptionValue(final String value) {
    try {
      return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
    } catch (Exception e) {
      return value;
    }
  }

  private ConnectionUriBlocklist() {}
}
