Feature: Pull replication

    @2.17.0
    @PreMerge
    @PullReplication
    Scenario: Pull replication (nominal case)
    # Objects written before the installation
    Given a "Versioned" bucket on "Primary" site
    And 2 objects "obj" of size 100 bytes on "Primary" site
    And i overwrite object "obj-1" with 200 bytes on "Primary" site

    Given a pull replication installed
    Then the DR source should be in phase "Running"
    And the DR sink should be in phase "Running"
    And object "obj-1" should have the same versions on both sites
    And object "obj-2" should have the same versions on both sites

    # New objects, new versions and tags
    Given 2 objects "new" of size 100 bytes on "Primary" site
    And i overwrite object "obj-2" with 300 bytes on "Primary" site
    Then object "new-1" should have the same versions on both sites
    And object "new-2" should have the same versions on both sites
    And object "obj-2" should have the same versions on both sites
    When i tag object "new-1" on "Primary" site
    Then object "new-1" should have the same tags on both sites

    # Deletes
    When i delete object "new-2" on "Primary" site
    Then object "new-2" should "not" exist on "DR" site
    When i put a delete marker on object "obj-1" on "Primary" site
    Then object "obj-1" should have the same versions on both sites
    And object "obj-1" should "not" exist on "DR" site

    # The replicated bucket is read-only on the sink
    Then writing to the bucket should be refused on "DR" site
