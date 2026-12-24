package com.mongodb.kafka.connect.source.topic.mapping;

import static com.mongodb.kafka.connect.source.MongoSourceConfig.TOPIC_NAMESPACE_MAP_CONFIG;
import static com.mongodb.kafka.connect.util.ConfigHelper.documentFromString;
import static java.lang.String.format;
import static java.util.Collections.singleton;

import java.util.Map.Entry;
import java.util.Set;
import java.util.stream.Collectors;

import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.Document;

import com.mongodb.kafka.connect.source.MongoSourceConfig;
import com.mongodb.kafka.connect.util.ConnectConfigException;

/**
 * Publishes every change stream event to the topic {@link DefaultTopicMapper} computes for the
 * {@code *} entry of {@code topic.namespace.map}, which must be its only entry with a non-empty
 * topic, without looking the namespace up. Events without a namespace, such as invalidate, are
 * dropped.
 */
public class ConstantTopicMapper implements TopicMapper {
  private static final String WILDCARD_NAMESPACE_PATTERN = "*";

  private String topic;

  @Override
  public void configure(final MongoSourceConfig config) {
    DefaultTopicMapper defaultTopicMapper = new DefaultTopicMapper();
    defaultTopicMapper.configure(config);

    String topicNamespaceMap = config.getString(TOPIC_NAMESPACE_MAP_CONFIG);
    Set<String> namespacePatterns =
        documentFromString(topicNamespaceMap).orElse(new Document()).entrySet().stream()
            .filter(pair -> !((String) pair.getValue()).isEmpty())
            .map(Entry::getKey)
            .collect(Collectors.toSet());
    if (!namespacePatterns.equals(singleton(WILDCARD_NAMESPACE_PATTERN))) {
      throw new ConnectConfigException(
          TOPIC_NAMESPACE_MAP_CONFIG,
          topicNamespaceMap,
          format(
              "%s requires '%s' to be the only namespace pattern with a non-empty topic",
              getClass().getSimpleName(), WILDCARD_NAMESPACE_PATTERN));
    }

    // With only the wildcard entry, the default mapper gives the same topic for any database.
    topic =
        defaultTopicMapper.getTopic(
            new BsonDocument("ns", new BsonDocument("db", new BsonString("db"))));
  }

  @Override
  public String getTopic(final BsonDocument changeStreamDocument) {
    return changeStreamDocument.containsKey("ns") ? topic : "";
  }
}
