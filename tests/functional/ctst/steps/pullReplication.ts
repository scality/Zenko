import { Given, Then, When } from '@cucumber/cucumber';
import assert from 'assert';
import { ListBucketsOutput, ListObjectVersionsOutput, Tag } from '@aws-sdk/client-s3';
import { S3 } from 'cli-testing';
import Zenko from 'world/Zenko';
import { safeJsonParse, sleep } from 'common/utils';
import { installDR, installStepTimeout, useSiteIdentity } from './pra';

const replicationTimeout = 120000;
const replicationStepTimeout = replicationTimeout + 30000;

Given('a pull replication installed', { timeout: installStepTimeout }, async function (this: Zenko) {
    this.addToSaved('drAccountName', Zenko.sites['sink'].accountName);
    useSiteIdentity(this, 'DR');
    const res = await S3.listBuckets({});
    assert.ifError(res.err);
    const owner = safeJsonParse<ListBucketsOutput>(res.stdout).result?.Owner;
    assert(owner?.ID, 'cannot find the canonical ID of the account of the DR site');

    await installDR(this, {
        kafkaClusterLocation: 'source',
        filterBuckets: this.getSaved<string>('bucketName'),
        filterLocations: 'us-east-1',
        targetOwnerCanonicalId: owner.ID,
        targetOwnerDisplayName: owner.DisplayName,
        createServiceIdentity: true,
        locationName: 'e2e-pull-replication-source',
        locationS3Endpoint: 'http://s3.zenko.local:80',
        locationStsEndpoint: 'http://sts.zenko.local:80',
    });
});

async function listVersionsOnSite(world: Zenko, objectName: string, site: string) {
    useSiteIdentity(world, site);
    const res = await S3.listObjectVersions({
        bucket: world.getSaved<string>('bucketName'),
        prefix: objectName,
        maxItems: '1000',
    });
    assert.ifError(res.err);
    const parsed = safeJsonParse<ListObjectVersionsOutput>(res.stdout || '{}');
    assert(parsed.ok, `cannot parse the versions of "${objectName}" on the ${site} site: ${parsed.error}`);

    const isObject = ({ Key }: { Key?: string }) => Key === objectName;
    return {
        versions: (parsed.result?.Versions || [])
            .filter(isObject)
            .map(({ VersionId, IsLatest, ETag, Size }) => ({ VersionId, IsLatest, ETag, Size })),
        deleteMarkers: (parsed.result?.DeleteMarkers || [])
            .filter(isObject)
            .map(({ VersionId, IsLatest }) => ({ VersionId, IsLatest })),
    };
}

async function getTagsOnSite(world: Zenko, objectName: string, site: string) {
    useSiteIdentity(world, site);
    const res = await S3.getObjectTagging({
        bucket: world.getSaved<string>('bucketName'),
        key: objectName,
    });
    assert.ifError(res.err);
    const parsed = safeJsonParse<{ TagSet?: Tag[] }>(res.stdout);
    assert(parsed.ok, `cannot parse the tags of "${objectName}" on the ${site} site: ${parsed.error}`);
    return parsed.result?.TagSet || [];
}

async function waitForSameOnBothSites<T>(getOnSite: (site: string) => Promise<T>) {
    const expected = await getOnSite('Primary');
    const start = Date.now();

    for (;;) {
        try {
            assert.deepStrictEqual(await getOnSite('DR'), expected);
            return expected;
        } catch (err) {
            if (Date.now() - start > replicationTimeout) {
                throw err;
            }
        }
        await sleep(1000);
    }
}

Then(
    'object {string} should have the same versions on both sites',
    { timeout: replicationStepTimeout },
    async function (this: Zenko, objectName: string) {
        const { versions } = await waitForSameOnBothSites(site => listVersionsOnSite(this, objectName, site));
        assert(versions.length > 0, `object "${objectName}" has no version on the Primary site`);

        useSiteIdentity(this, 'DR');
        for (const { VersionId: versionId } of versions) {
            const res = await S3.getObject({ bucket: this.getSaved<string>('bucketName'), key: objectName, versionId });
            assert.ifError(res.err);
        }
    },
);

Then(
    'object {string} should have the same tags on both sites',
    { timeout: replicationStepTimeout },
    async function (this: Zenko, objectName: string) {
        const tags = await waitForSameOnBothSites(site => getTagsOnSite(this, objectName, site));
        assert(tags.length > 0, `object "${objectName}" has no tag on the Primary site`);
    },
);

Then('writing to the bucket should be refused on {string} site', async function (this: Zenko, site: string) {
    useSiteIdentity(this, site);
    const res = await S3.putObject({ bucket: this.getSaved<string>('bucketName'), key: 'refused' });
    assert(res.err?.includes('InvalidBucketState'), `expected InvalidBucketState, got ${res.err}`);
});

When('i tag object {string} on {string} site', async function (this: Zenko, objectName: string, site: string) {
    useSiteIdentity(this, site);
    const res = await S3.putObjectTagging({
        bucket: this.getSaved<string>('bucketName'),
        key: objectName,
        tagging: JSON.stringify({ TagSet: [{ Key: 'replicated', Value: 'true' }] }),
    });
    assert.ifError(res.err);
});

When(
    'i put a delete marker on object {string} on {string} site',
    async function (this: Zenko, objectName: string, site: string) {
        useSiteIdentity(this, site);
        const res = await S3.deleteObject({ bucket: this.getSaved<string>('bucketName'), key: objectName });
        assert.ifError(res.err);
    },
);
