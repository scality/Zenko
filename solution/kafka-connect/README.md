# Kafka Connect Docker Image

Kafka Connect on our Kafka image, with the Prometheus JMX exporter and the
[MongoDB Kafka connector](https://github.com/mongodb/mongo-kafka).

The connector is built from `mongo-kafka/`, a [git subtree](https://github.com/git/git/blob/master/contrib/subtree/git-subtree.adoc)
of the upstream repository with our changes committed on top. To list them:

```sh
git log --oneline --no-merges --invert-grep --grep="^Squashed 'solution/kafka-connect/mongo-kafka/'" -- solution/kafka-connect/mongo-kafka
```

## Updating the connector

Fetch the upstream release tag and merge its commit into the subtree:

```sh
git fetch https://github.com/mongodb/mongo-kafka.git refs/tags/r<version>
git subtree merge --squash --prefix=solution/kafka-connect/mongo-kafka FETCH_HEAD
```

Resolve conflicts with our changes as in any merge, then set `mongodb-connector.tag` in `solution/deps.yaml` to
`<version>` and `kafka-connect.tag` to `<kafka tag>-<version>`. The image build checks that the connector version
matches `mongodb-connector.tag`, and runs the connector's unit tests.

To build and test the connector outside Docker, with a JDK 17:

```sh
cd solution/kafka-connect/mongo-kafka
./gradlew -PconnectorVersion=<version> spotlessApply allJar test
```
