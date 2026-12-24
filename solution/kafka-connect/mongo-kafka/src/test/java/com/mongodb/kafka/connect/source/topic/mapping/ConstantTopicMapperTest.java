package com.mongodb.kafka.connect.source.topic.mapping;

import static com.mongodb.kafka.connect.source.MongoSourceConfig.TOPIC_MAPPER_CONFIG;
import static com.mongodb.kafka.connect.source.MongoSourceConfig.TOPIC_NAMESPACE_MAP_CONFIG;
import static com.mongodb.kafka.connect.source.MongoSourceConfig.TOPIC_PREFIX_CONFIG;
import static com.mongodb.kafka.connect.source.MongoSourceConfig.TOPIC_SEPARATOR_CONFIG;
import static com.mongodb.kafka.connect.source.MongoSourceConfig.TOPIC_SUFFIX_CONFIG;
import static com.mongodb.kafka.connect.source.SourceTestHelper.createSourceConfig;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.common.config.ConfigException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.bson.BsonDocument;

import com.mongodb.kafka.connect.source.MongoSourceConfig;

public class ConstantTopicMapperTest {
  private static final String PREFIX = "prefix";
  private static final String SUFFIX = "suffix";
  private static final String WILDCARD_ONLY_TOPIC_NAMESPACE_MAP = "{'*': 'topicOne'}";

  @Test
  @DisplayName("test produces the wildcard topic for every document with a namespace")
  void testProducesTheWildcardTopic() {
    ConstantTopicMapper mapper =
        createMapper(createSourceConfig(config(WILDCARD_ONLY_TOPIC_NAMESPACE_MAP)));
    assertAll(
        () -> assertEquals("topicOne", mapper.getTopic(parse("{ns: {db: 'myDb', coll: 'c'}}"))),
        () -> assertEquals("topicOne", mapper.getTopic(parse("{ns: {db: 'otherDb'}}"))),
        () -> assertEquals("topicOne", mapper.getTopic(parse("{ns: {coll: 'myColl'}}"))),
        () -> assertEquals("", mapper.getTopic(parse("{operationType: 'invalidate'}"))),
        () -> assertEquals("", mapper.getTopic(new BsonDocument())));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        WILDCARD_ONLY_TOPIC_NAMESPACE_MAP,
        "{'*': 'topicOne', 'myDb': '', 'myDb.myColl': '', '/my.*': ''}",
        "{'*': '', '*': 'topicOne'}"
      })
  @DisplayName("test produces the same topic as the default mapper")
  void testProducesTheDefaultMapperTopic(final String topicNamespaceMap) {
    BsonDocument changeStreamDocument = parse("{ns: {db: 'myDb', coll: 'myColl'}}");
    Map<String, String> decorated = config(topicNamespaceMap);
    decorated.put(TOPIC_PREFIX_CONFIG, PREFIX);
    decorated.put(TOPIC_SUFFIX_CONFIG, SUFFIX);
    Map<String, String> separated = new HashMap<>(decorated);
    separated.put(TOPIC_SEPARATOR_CONFIG, "-");
    assertAll(
        () -> assertEquals("prefix.topicOne.suffix", topic(decorated, changeStreamDocument)),
        () -> assertEquals("prefix-topicOne-suffix", topic(separated, changeStreamDocument)));
    for (Map<String, String> configProperties :
        asList(config(topicNamespaceMap), decorated, separated)) {
      DefaultTopicMapper defaultMapper = new DefaultTopicMapper();
      defaultMapper.configure(createSourceConfig(configProperties));
      assertEquals(
          defaultMapper.getTopic(changeStreamDocument),
          topic(configProperties, changeStreamDocument));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "{}",
        "{'*': ''}",
        "{'myDb': 'topicOne'}",
        "{'*': 'topicOne', 'myDb': 'topicTwo'}",
        "{'*': 'topicOne', 'myDb.myColl': 'topicTwo'}",
        "{'*': 'topicOne', '/my.*': 'topicTwo'}",
        "{'*': 1}",
        "{'*': 'topicOne', '/[invalid': ''}"
      })
  @DisplayName("test requires the wildcard to be the only entry")
  void testRequiresWildcardOnly(final String topicNamespaceMap) {
    Map<String, String> configProperties = config(topicNamespaceMap);
    configProperties.put(TOPIC_MAPPER_CONFIG, ConstantTopicMapper.class.getName());
    assertAll(
        () ->
            assertThrows(
                ConfigException.class,
                () -> createMapper(createSourceConfig(config(topicNamespaceMap)))),
        () -> assertThrows(ConfigException.class, () -> createSourceConfig(configProperties)));
  }

  @Test
  @DisplayName("test is selected by the topic mapper configuration")
  void testTopicMapperConfig() {
    Map<String, String> configProperties = config(WILDCARD_ONLY_TOPIC_NAMESPACE_MAP);
    configProperties.put(TOPIC_MAPPER_CONFIG, ConstantTopicMapper.class.getName());
    TopicMapper mapper = createSourceConfig(configProperties).getTopicMapper();
    assertAll(
        () -> assertEquals(ConstantTopicMapper.class, mapper.getClass()),
        () -> assertEquals("topicOne", mapper.getTopic(parse("{ns: {db: 'myDb'}}"))));
  }

  private static Map<String, String> config(final String topicNamespaceMap) {
    Map<String, String> configProperties = new HashMap<>();
    configProperties.put(TOPIC_NAMESPACE_MAP_CONFIG, topicNamespaceMap);
    return configProperties;
  }

  private static String topic(
      final Map<String, String> configProperties, final BsonDocument changeStreamDocument) {
    return createMapper(createSourceConfig(configProperties)).getTopic(changeStreamDocument);
  }

  private static ConstantTopicMapper createMapper(final MongoSourceConfig config) {
    ConstantTopicMapper topicMapper = new ConstantTopicMapper();
    topicMapper.configure(config);
    return topicMapper;
  }

  private static BsonDocument parse(final String json) {
    return BsonDocument.parse(json);
  }
}
