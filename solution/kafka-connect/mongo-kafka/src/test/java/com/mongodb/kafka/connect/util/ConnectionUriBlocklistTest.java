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

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.apache.kafka.common.config.Config;
import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.config.ConfigValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;

class ConnectionUriBlocklistTest {

  private static final String CONNECTION_URI = "connection.uri";
  private static final String FILE_READING_OPTIONS =
      "tlsCertificateKeyFile,tlsCertificateKeyFilePassword";
  private static final String AMBIENT_MECHANISMS = "MONGODB-AWS,MONGODB-OIDC,GSSAPI,MONGODB-X509";

  @BeforeEach
  void configureWorkerBlocklists() {
    // Most tests exercise a configured worker; the default tests below clear these first
    System.setProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY, FILE_READING_OPTIONS);
    System.setProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY, AMBIENT_MECHANISMS);
  }

  @AfterEach
  void clearSettings() {
    System.clearProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY);
    System.clearProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY);
  }

  @Test
  @DisplayName("Should block nothing unless the administrator opts in")
  void testBlocklistsAreEmptyByDefault() {
    System.clearProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY);
    System.clearProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY);

    assertEquals(emptyList(), ConnectionUriBlocklist.blockedOptions());
    assertEquals(emptyList(), ConnectionUriBlocklist.blockedAuthMechanisms());
    assertEquals(
        "",
        getErrorMessages(
            validateConnectionUri(
                "mongodb://localhost:27017/?authMechanism=MONGODB-AWS"
                    + "&tlsCertificateKeyFile=/etc/passwd")));
  }

  @Test
  @DisplayName("Should parse the administrator's comma-separated blocklist")
  void testParseBlockedOptions() {
    assertEquals(emptyList(), ConnectionUriBlocklist.parseBlocklist(null));
    assertEquals(emptyList(), ConnectionUriBlocklist.parseBlocklist(""));
    assertEquals(
        asList("tlsCertificateKeyFile", "replicaSet"),
        ConnectionUriBlocklist.parseBlocklist(" tlsCertificateKeyFile , , replicaSet "));
  }

  @Test
  @DisplayName("Should apply the blocklist from the system property")
  void testSystemPropertyBlocksOptions() {
    System.setProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY, FILE_READING_OPTIONS);

    assertEquals(
        asList("tlsCertificateKeyFile", "tlsCertificateKeyFilePassword"),
        ConnectionUriBlocklist.blockedOptions());
    assertBlocked(
        "mongodb://localhost:27017/?tlsCertificateKeyFile=/etc/passwd&connectTimeoutMS=1000",
        "tlsCertificateKeyFile");
    // The driver accepts ';' as an option separator
    assertBlocked(
        "mongodb://localhost:27017/?connectTimeoutMS=1000;tlsCertificateKeyFile=/etc/passwd",
        "tlsCertificateKeyFile");
    assertBlocked(
        "mongodb://localhost:27017/?tlsCertificateKeyFilePassword=secret",
        "tlsCertificateKeyFilePassword");
    // Matching is case-insensitive
    assertBlocked(
        "mongodb://localhost:27017/?TLSCERTIFICATEKEYFILE=/etc/passwd", "TLSCERTIFICATEKEYFILE");
  }

  @Test
  @DisplayName("Should let the administrator block individual authentication mechanisms")
  void testBlockedAuthMechanisms() {
    System.setProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY, "MONGODB-X509");

    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=MONGODB-AWS"));
    String problem =
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=mongodb-x509");
    assertTrue(problem != null && problem.contains("MONGODB-X509"), "got: " + problem);
    assertTrue(
        problem.contains(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY),
        "expected the remedy setting to be named, got: " + problem);
  }

  @Test
  @DisplayName("Should apply the administrator's authentication mechanism blocklist")
  void testSystemPropertyBlocksAuthMechanisms() {
    System.setProperty(
        ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY, " PLAIN , GSSAPI , ");

    assertEquals(asList("PLAIN", "GSSAPI"), ConnectionUriBlocklist.blockedAuthMechanisms());
    String problem =
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=plain");
    assertTrue(problem != null && problem.contains("PLAIN"), "got: " + problem);
    assertTrue(
        problem.contains(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY),
        "expected the configured setting to be named, got: " + problem);
    // The configured list replaces the defaults, so an ambient mechanism can be allowed
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=MONGODB-AWS"));
  }

  @Test
  @DisplayName("Should block nothing when the authentication mechanism blocklist is empty")
  void testEmptyAuthMechanismBlocklistDisablesCheck() {
    System.setProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY, "");

    assertEquals(emptyList(), ConnectionUriBlocklist.blockedAuthMechanisms());
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=MONGODB-AWS"));
  }

  @Test
  @DisplayName("Should reject blocked credential mechanisms however the credential was supplied")
  void testCredentialMechanismIsChecked() {
    // A custom credential provider supplies a credential without going through the connection
    // uri, so the mechanism has to be checked on the built client settings as well
    ConfigException awsException =
        assertThrows(
            ConfigException.class,
            () ->
                ConnectionUriBlocklist.validateCredentialMechanism(
                    settingsWithCredential(MongoCredential.createAwsCredential(null, null))));
    assertTrue(
        awsException.getMessage().contains("MONGODB-AWS"),
        "expected the mechanism to be named, got: " + awsException.getMessage());
    assertTrue(
        awsException.getMessage().contains(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY),
        "expected the remedy setting to be named, got: " + awsException.getMessage());
    assertThrows(
        ConfigException.class,
        () ->
            ConnectionUriBlocklist.validateCredentialMechanism(
                settingsWithCredential(MongoCredential.createMongoX509Credential())));
  }

  @Test
  @DisplayName("Should allow credentials whose mechanism is not blocked")
  void testAllowedCredentialMechanismsPass() {
    ConnectionUriBlocklist.validateCredentialMechanism(
        settingsWithCredential(
            MongoCredential.createScramSha256Credential("user", "admin", "secret".toCharArray())));

    // Nothing is blocked unless the administrator opts in
    System.clearProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY);
    ConnectionUriBlocklist.validateCredentialMechanism(
        settingsWithCredential(MongoCredential.createAwsCredential(null, null)));
  }

  @Test
  @DisplayName("Should reject credentials that let the driver negotiate a blocked mechanism")
  void testDefaultMechanismCredentialIsChecked() {
    // A credential without an explicit mechanism, as produced by e.g.
    // mongodb://user:password@host/,
    // negotiates SCRAM-SHA-1 or SCRAM-SHA-256 - which must not be able to bypass the blocklist
    SystemProperties.with(
        ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY,
        "SCRAM-SHA-1,SCRAM-SHA-256",
        () -> {
          ConfigException negotiatedException =
              assertThrows(
                  ConfigException.class,
                  () ->
                      ConnectionUriBlocklist.validateCredentialMechanism(
                          settingsWithCredential(
                              MongoCredential.createCredential(
                                  "user", "admin", "secret".toCharArray()))));
          assertTrue(
              negotiatedException.getMessage().contains("SCRAM-SHA-256"),
              "expected the negotiated mechanism to be named, got: "
                  + negotiatedException.getMessage());
          assertTrue(
              negotiatedException.getMessage().contains("'authMechanism'"),
              "expected the explicit-mechanism remedy to be named, got: "
                  + negotiatedException.getMessage());
          assertTrue(
              negotiatedException
                  .getMessage()
                  .contains(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY),
              "expected the remedy setting to be named, got: " + negotiatedException.getMessage());

          // An explicit allowed mechanism passes
          ConnectionUriBlocklist.validateCredentialMechanism(
              settingsWithCredential(
                  MongoCredential.createPlainCredential("user", "admin", "secret".toCharArray())));
        });
  }

  @Test
  @DisplayName(
      "Should allow default-mechanism credentials when negotiation cannot select a blocked one")
  void testDefaultMechanismCredentialPassesWhenSafe() {
    // The default (ambient) blocklist names no SCRAM mechanism, so negotiation is safe
    ConnectionUriBlocklist.validateCredentialMechanism(
        settingsWithCredential(
            MongoCredential.createCredential("user", "admin", "secret".toCharArray())));

    // An administrator blocking a non-negotiable mechanism leaves negotiation alone as well
    SystemProperties.with(
        ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY,
        "MONGODB-AWS",
        () ->
            ConnectionUriBlocklist.validateCredentialMechanism(
                settingsWithCredential(
                    MongoCredential.createCredential("user", "admin", "secret".toCharArray()))));
  }

  @Test
  @DisplayName("Should allow clients without a credential when the blocklist is configured")
  void testClientWithoutCredentialPasses() {
    ConnectionUriBlocklist.validateCredentialMechanism(
        MongoClientSettings.builder()
            .applyConnectionString(new ConnectionString("mongodb://localhost:27017"))
            .build());
  }

  private static MongoClientSettings settingsWithCredential(final MongoCredential credential) {
    return MongoClientSettings.builder()
        .applyConnectionString(new ConnectionString("mongodb://localhost:27017"))
        .credential(credential)
        .build();
  }

  @Test
  @DisplayName("Should allow authentication mechanisms that use credentials from the uri")
  void testNonAmbientMechanismsAreAllowed() {
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem("mongodb://localhost:27017/"));
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=SCRAM-SHA-256"));
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=DEFAULT"));
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=PLAIN"));
  }

  @Test
  @DisplayName("Should reject MONGODB-AWS even with credentials supplied in the uri")
  void testMongoDbAwsWithCredentialsIsBlocked() {
    assertAmbient(
        "mongodb://accessKey:secretKey@localhost:27017/?authMechanism=MONGODB-AWS", "MONGODB-AWS");
    assertAmbient(
        "mongodb+srv://accessKey:secretKey@localhost:27017/?authMechanism=MONGODB-AWS",
        "MONGODB-AWS");
  }

  @Test
  @DisplayName("Should reject MONGODB-AWS without credentials supplied in the uri")
  void testMongoDbAwsWithoutCredentialsIsBlocked() {
    assertAmbient("mongodb://localhost:27017/?authMechanism=MONGODB-AWS", "MONGODB-AWS");
    assertAmbient("mongodb://localhost:27017/?authmechanism=MONGODB-AWS", "MONGODB-AWS");
    // The driver accepts ';' as an option separator
    assertAmbient("mongodb://localhost:27017/?appName=x;authMechanism=MONGODB-AWS", "MONGODB-AWS");
    assertAmbient("mongodb://accessKey@localhost:27017/?authMechanism=MONGODB-AWS", "MONGODB-AWS");
    assertAmbient("mongodb://:secretKey@localhost:27017/?authMechanism=MONGODB-AWS", "MONGODB-AWS");
    assertAmbient("mongodb+srv://localhost:27017/?authMechanism=MONGODB-AWS", "MONGODB-AWS");
  }

  @Test
  @DisplayName("Should reject authentication mechanisms that use the host environment")
  void testAmbientMechanismsAreBlocked() {
    assertAmbient("mongodb://localhost:27017/?authMechanism=MONGODB-OIDC", "MONGODB-OIDC");
    assertAmbient(
        "mongodb://localhost:27017/?authMechanism=MONGODB-OIDC"
            + "&authMechanismProperties=ENVIRONMENT:azure",
        "MONGODB-OIDC");
    assertAmbient("mongodb://localhost:27017/?authMechanism=GSSAPI", "GSSAPI");
    assertAmbient("mongodb://localhost:27017/?authMechanism=MONGODB-X509", "MONGODB-X509");
    // Case-insensitive
    assertAmbient("mongodb://localhost:27017/?authMechanism=gssapi", "GSSAPI");
    assertAmbient("mongodb://localhost:27017/?AUTHMECHANISM=mongodb-aws", "MONGODB-AWS");
  }

  @Test
  @DisplayName("Should use the last value for duplicated options, as the driver does")
  void testDuplicatedOptionsUseLastValue() {
    assertEquals(
        "MONGODB-AWS",
        ConnectionUriBlocklist.getOption(
            "mongodb://localhost:27017/?authMechanism=SCRAM-SHA-256&authMechanism=MONGODB-AWS",
            "authMechanism"));
    // A safe first value must not mask the ambient mechanism the driver actually uses
    assertAmbient(
        "mongodb://localhost:27017/?authMechanism=SCRAM-SHA-256&authMechanism=MONGODB-AWS",
        "MONGODB-AWS");
    // A blocked first value does not matter when the driver uses a safe last value
    assertNull(
        ConnectionUriBlocklist.findBlockedAuthMechanismProblem(
            "mongodb://localhost:27017/?authMechanism=MONGODB-AWS&authMechanism=SCRAM-SHA-256"));
  }

  @Test
  @DisplayName("Should report a blocked option present at any position, even when overridden")
  void testBlockedOptionsAreReportedForAnyOccurrence() {
    // Unlike authMechanism, where the driver's last-value-wins behavior is mirrored, any
    // occurrence of a blocked option is reported. This deliberately over-blocks relative to the
    // driver: the administrator's policy must not be defeated by repeating an option, even
    // though the driver itself would apply only the last value.
    assertEquals(
        blocked("replicaSet"),
        ConnectionUriBlocklist.findBlockedOptions(
            "mongodb://localhost:27017/?replicaSet=rs0&replicaSet=other",
            singletonList("replicaSet")));
  }

  @Test
  @DisplayName("Should report multiple problems together")
  void testMultipleProblemsReportedTogether() {
    System.setProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY, FILE_READING_OPTIONS);
    String errorMessages =
        getErrorMessages(
            validateConnectionUri(
                "mongodb://localhost:27017/?authMechanism=MONGODB-X509"
                    + "&tlsCertificateKeyFile=/etc/cert.pem&tlsCertificateKeyFilePassword=secret"));
    assertTrue(
        errorMessages.contains("MONGODB-X509"), "expected the mechanism, got: " + errorMessages);
    assertTrue(
        errorMessages.contains("'tlsCertificateKeyFile'"),
        "expected the first option, got: " + errorMessages);
    assertTrue(
        errorMessages.contains("'tlsCertificateKeyFilePassword'"),
        "expected the second option, got: " + errorMessages);
    assertTrue(
        errorMessages.contains(
            "options are blocked by the '"
                + ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY
                + "' Connect worker setting"),
        "expected a single grouped sentence for the options, got: " + errorMessages);
    // The two options are reported with the plural phrasing, not one at a time
    assertFalse(
        errorMessages.contains("connection URI option is blocked"),
        "expected the plural option phrasing, got: " + errorMessages);
  }

  @Test
  @DisplayName("Should read connection string option values case-insensitively")
  void testGetOption() {
    assertEquals(
        "MONGODB-AWS",
        ConnectionUriBlocklist.getOption(
            "mongodb://localhost:27017/?authmechanism=MONGODB-AWS&x=y", "authMechanism"));
    assertEquals(
        "rs0",
        ConnectionUriBlocklist.getOption(
            "mongodb://localhost:27017/?replicaSet=rs0", "REPLICASET"));
    assertNull(ConnectionUriBlocklist.getOption("mongodb://localhost:27017/?x=y", "authMechanism"));
    assertEquals(
        "MONGODB-AWS",
        ConnectionUriBlocklist.getOption(
            "mongodb://localhost:27017/?appName=x;authMechanism=MONGODB-AWS", "authMechanism"));
    assertEquals(
        "MONGODB-AWS",
        ConnectionUriBlocklist.getOption(
            "mongodb://localhost:27017/?authMechanism=MONGODB%2DAWS", "authMechanism"));
    assertEquals(
        "MONGODB-AWS",
        ConnectionUriBlocklist.getOption(
            "mongodb://localhost:27017/?authMechanism=MONGODB-AWS&authMechanism =SCRAM-SHA-256",
            "authMechanism"));
  }

  @Test
  @DisplayName("Should also match locale-confused option names on non-ROOT locales")
  void testOptionNamesOnTurkishLocale() {
    Locale previous = Locale.getDefault();
    Locale.setDefault(new Locale("tr", "TR"));
    try {
      // The driver normalizes option names with Locale.ROOT and only warns about unrecognized
      // names, so under a Turkish locale it would silently ignore a name containing U+0130 (İ).
      // Matching under the default locale as well means such names are rejected instead of
      // being silently ignored - deliberately over-blocking for safety.
      assertBlocked(
          "mongodb://localhost:27017/?TLSCERTİFİCATEKEYFİLE=/etc/passwd", "TLSCERTİFİCATEKEYFİLE");
      assertAmbient("mongodb://localhost:27017/?AUTHMECHANİSM=MONGODB-AWS", "MONGODB-AWS");
    } finally {
      Locale.setDefault(previous);
    }
  }

  @Test
  @DisplayName("Should not match connection strings without a query")
  void testConnectionStringsWithoutQuery() {
    assertEquals(
        emptyBlocked(),
        ConnectionUriBlocklist.findBlockedOptions(
            "mongodb://user:secret@localhost:27017", singletonList("tlsCertificateKeyFile")));
  }

  @Test
  @DisplayName("Should allow any options when the blocklist is empty")
  void testEmptyBlocklistDisablesCheck() {
    assertEquals(
        emptyBlocked(),
        ConnectionUriBlocklist.findBlockedOptions(
            "mongodb://localhost:27017/?tlsCertificateKeyFile=/etc/passwd", emptyList()));
  }

  @Test
  @DisplayName("Should use a custom blocklist")
  void testCustomBlocklist() {
    // Only options in the blocklist are reported
    assertEquals(
        blocked("replicaSet"),
        ConnectionUriBlocklist.findBlockedOptions(
            "mongodb://localhost:27017/?replicaSet=rs0&proxyHost=attacker.example",
            singletonList("replicaSet")));
    assertEquals(
        blocked("proxyHost", "tlsInsecure"),
        ConnectionUriBlocklist.findBlockedOptions(
            "mongodb://localhost:27017/?proxyHost=attacker.example&tlsInsecure=true",
            asList("proxyHost", "tlsInsecure")));
  }

  @Test
  @DisplayName("Should throw without exposing the connection string")
  void testValidateConnectionStringOptions() {
    System.setProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY, FILE_READING_OPTIONS);

    String uri = "mongodb://localhost:27017/?authMechanism=MONGODB-AWS";
    ConfigException e =
        assertThrows(
            ConfigException.class,
            () -> ConnectionUriBlocklist.validateConnectionStringOptions(CONNECTION_URI, uri));
    assertTrue(
        e.getMessage().contains("MONGODB-AWS"),
        "expected the mechanism to be named, got: " + e.getMessage());
    assertFalse(e.getMessage().contains("localhost"), "error message must not contain the hosts");

    String uriWithBlockedOption =
        "mongodb://user:super-secret@localhost:27017/?tlsCertificateKeyFile=/etc/passwd";
    ConfigException e2 =
        assertThrows(
            ConfigException.class,
            () ->
                ConnectionUriBlocklist.validateConnectionStringOptions(
                    CONNECTION_URI, uriWithBlockedOption));
    assertTrue(
        e2.getMessage().contains("tlsCertificateKeyFile"),
        "expected the blocked option to be named, got: " + e2.getMessage());
    assertFalse(
        e2.getMessage().contains("super-secret"), "error message must not contain the secret");

    // Authentication mechanisms added to the blocklist are rejected as well
    System.setProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY, "SCRAM-SHA-256");
    ConfigException e3 =
        assertThrows(
            ConfigException.class,
            () ->
                ConnectionUriBlocklist.validateConnectionStringOptions(
                    CONNECTION_URI,
                    "mongodb://user:super-secret@localhost:27017/"
                        + "?authMechanism=SCRAM-SHA-256"));
    assertTrue(
        e3.getMessage().contains("SCRAM-SHA-256"),
        "expected the mechanism to be named, got: " + e3.getMessage());
    assertFalse(
        e3.getMessage().contains("super-secret"), "error message must not contain the secret");
  }

  @Test
  @DisplayName("Should add error messages to the connection uri config value when rejected")
  void testValidateRawProperties() {
    Config config = validateConnectionUri("mongodb://localhost:27017/?authMechanism=MONGODB-AWS");
    assertTrue(
        getErrorMessages(config).contains("MONGODB-AWS"),
        "expected the mechanism to be named, got: " + getErrorMessages(config));

    config = validateConnectionUri("mongodb://localhost:27017/?connectTimeoutMS=1000");
    assertEquals("", getErrorMessages(config));
  }

  @Test
  @DisplayName("Should respect the system property blocklist")
  void testValidateRawPropertiesWithBlockedOptions() {
    System.setProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY, "connectTimeoutMS");
    assertEquals(
        "",
        getErrorMessages(
            validateConnectionUri("mongodb://localhost:27017/?proxyHost=attacker.example")));

    String errorMessages =
        getErrorMessages(validateConnectionUri("mongodb://localhost:27017/?connectTimeoutMS=1000"));
    assertTrue(
        errorMessages.contains(
            "The 'connectTimeoutMS' connection URI option is blocked by the '"
                + ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY),
        "expected the blocked option to be applied, got: " + errorMessages);
  }

  @Test
  @DisplayName("Should allow mechanisms the administrator's blocklist does not name")
  void testMechanismsAllowedByConfiguredBlocklist() {
    String uri = "mongodb://localhost:27017/?authMechanism=MONGODB-AWS";

    // The configured list replaces the defaults, so MONGODB-AWS is allowed
    System.setProperty(ConnectionUriBlocklist.BLOCKED_AUTH_MECHANISMS_PROPERTY, "GSSAPI");
    ConnectionUriBlocklist.validateConnectionStringOptions(CONNECTION_URI, uri);
    assertEquals("", getErrorMessages(validateConnectionUri(uri)));

    // Blocked options are still enforced
    System.setProperty(ConnectionUriBlocklist.BLOCKED_OPTIONS_PROPERTY, "tlsCertificateKeyFile");
    assertTrue(
        getErrorMessages(
                validateConnectionUri(
                    "mongodb://localhost:27017/?tlsCertificateKeyFile=/etc/cert.pem"))
            .contains("tlsCertificateKeyFile"));
  }

  private static Config validateConnectionUri(final String uri) {
    ConfigDef configDef = new ConfigDef();
    configDef.define(
        CONNECTION_URI,
        ConfigDef.Type.PASSWORD,
        "mongodb://localhost:27017",
        ConnectionUriBlocklist.connectionUriValidator(),
        ConfigDef.Importance.HIGH,
        "connection uri");
    return new Config(configDef.validate(singletonMap(CONNECTION_URI, uri)));
  }

  private static String getErrorMessages(final Config config) {
    Optional<ConfigValue> configValue = ConfigHelper.getConfigByName(config, CONNECTION_URI);
    assertTrue(configValue.isPresent());
    return String.join("; ", configValue.get().errorMessages());
  }

  private static void assertAmbient(final String connectionString, final String mechanism) {
    String problem = ConnectionUriBlocklist.findBlockedAuthMechanismProblem(connectionString);
    assertTrue(
        problem != null && problem.contains(mechanism),
        "expected " + mechanism + " to be rejected, got: " + problem);
  }

  private static void assertBlocked(final String connectionString, final String... expected) {
    assertEquals(
        blocked(expected),
        ConnectionUriBlocklist.findBlockedOptions(
            connectionString, ConnectionUriBlocklist.blockedOptions()));
  }

  private static Set<String> emptyBlocked() {
    return new LinkedHashSet<>();
  }

  private static Set<String> blocked(final String... values) {
    return new LinkedHashSet<>(asList(values));
  }
}
