import { Given, Then, When } from '@cucumber/cucumber';
import Zenko from 'world/Zenko';
import ZenkoDrctl from './dr/drctl';
import { displayCRStatus, getDRSink, getDRSource } from './utils/kubernetes';
import { putObject, restoreObject, verifyObjectLocation } from 'steps/utils/utils';
import { DeleteObjectCommand, HeadObjectCommand } from '@aws-sdk/client-s3';
import { createUniqueBucket } from 'common/common';
import { ApiResult, settle } from 'common/result';
import constants from 'common/constants';
import { safeJsonParse, sleep } from 'common/utils';
import { PrometheusDriver } from 'prometheus-query';
import assert from 'assert';
import { EntityType, Site } from 'world/Zenko';

enum ZenkoDrSinkPhases {
    ZenkoDRSinkPhaseNew = 'New',
    ZenkoDRSinkPhaseBootstrapWaiting = 'Bootstrap:Waiting',
    ZenkoDRSinkPhaseBootstrapReceiving = 'Bootstrap:Receiving',
    ZenkoDRSinkPhaseBootstrapFailed = 'Bootstrap:Failed',
    ZenkoDRSinkPhaseRunning = 'Running',
    ZenkoDRSinkPhasePaused = 'Paused',
    ZenkoDRSinkPhaseFailover = 'Failover',
}

enum ZenkoDrSourcePhases {
    ZenkoDRSourcePhaseNew = 'New',
    ZenkoDRSourcePhaseBootstrapWaiting = 'Bootstrap:Waiting',
    ZenkoDRSourcePhaseBootstrapSending = 'Bootstrap:Sending',
    ZenkoDRSourcePhaseBootstrapFailed = 'Bootstrap:Failed',
    ZenkoDRSourcePhaseRunning = 'Running',
    ZenkoDRSourcePhasePaused = 'Paused',
}

interface DrState {
    source: {
        crStatus: {
            phase: ZenkoDrSourcePhases;
        };
    };
    sink: {
        crStatus: {
            phase: ZenkoDrSinkPhases;
        };
    };
}

function siteOf(site: string): Site {
    return site === 'DR' ? Site.DR : Site.PRIMARY;
}

// The test account on a site: on the DR site, the one replicated from the primary site
function siteAccount(world: Zenko, site: string) {
    const accountName = world.parameters.AccountName;
    return Zenko.getAccount(siteOf(site) === Site.DR ? `${accountName}-replicated` : accountName);
}

// The shared helpers sign as the current identity
function useSiteIdentity(world: Zenko, site: string) {
    world.useIdentity(siteAccount(world, site));
}

async function headObjectOnSite(world: Zenko, objectName: string, site: string) {
    return settle(
        world
            .clientsOf(siteAccount(world, site))
            .s3.send(new HeadObjectCommand({ Bucket: world.getSaved<string>('bucketName'), Key: objectName })),
    );
}

function throwUnlessMissing(res: ApiResult, objectName: string) {
    if (res.error && res.error.name !== 'NotFound') {
        throw new Error(`HeadObject error for "${objectName}": ${res.error.name}: ${res.error.message}`);
    }
}

async function installPRA(world: Zenko, sinkS3Endpoint = 'http://s3.zenko.local', timeout = '30m') {
    const kafkaExternalIpOption = world.parameters.KafkaExternalIps
        ? { kafkaExternalIps: world.parameters.KafkaExternalIps }
        : { kafkaExternalIpsDiscovery: true };

    return world.zenkoDrCtl?.install({
        sourceZenkoDrInstance: 'end2end-source',
        sinkZenkoDrInstance: 'end2end-pra-sink',
        kafkaPersistenceSize: '1Gi',
        kafkaPersistenceStorageClassName: '-',
        kafkaPersistenceSelector: 'app=kafka-dr-sink',
        locations: 'e2e-cold', // comma-separated list
        s3Bucket: 'dump-db',
        sinkZenkoInstance: 'end2end-pra',
        sinkZenkoNamespace: 'default',
        sourceZenkoInstance: 'end2end',
        sourceZenkoNamespace: 'default',
        sourceS3Endpoint: 'http://s3.zenko.local',
        sinkS3Endpoint,
        prometheusService: world.parameters.PrometheusService,
        prometheusHostname: 'prom.dr.zenko.local',
        prometheusExternalIpsDiscovery: true,
        ...kafkaExternalIpOption,
        timeout,
    });
}

export function preparePRA(world: Zenko) {
    // eslint-disable-next-line no-param-reassign
    world.zenkoDrCtl = new ZenkoDrctl(world);
}

export async function displayDebuggingInformation(world: Zenko) {
    await displayCRStatus(world);
    const drSource = await getDRSource(world);
    const drSink = await getDRSink(world);

    world.logger.debug('Zenko DR custom resources', {
        drSink,
        drSource,
    });
}

async function waitForPhase(
    world: Zenko,
    target: 'source' | 'sink',
    state: ZenkoDrSinkPhases | ZenkoDrSourcePhases,
    timeout = 130000,
): Promise<boolean> {
    const start = Date.now();

    while (Date.now() - start < timeout) {
        let phase;

        const currentStatus = await world.zenkoDrCtl?.status({
            sinkZenkoNamespace: 'default',
            sourceZenkoNamespace: 'default',
            sinkZenkoDrInstance: 'end2end-pra-sink',
            sourceZenkoDrInstance: 'end2end-source',
            outputFormat: 'json',
        });

        if (!currentStatus) {
            world.logger.debug('Failed to get DR status', {
                currentStatus,
            });
            throw new Error('Failed to get DR status');
        }

        const lines = currentStatus.split('\n');
        let parsedStatus: DrState | null = null;

        for (const line of lines) {
            try {
                const json = safeJsonParse<DrState>(line);
                if (json.ok && json.result?.source && json.result?.source) {
                    parsedStatus = json.result;
                    break;
                }
            } catch (err) {
                world.logger.debug('Failed to parse DR status line', { line, err });
                continue;
            }
        }

        if (!parsedStatus) {
            world.logger.debug('Failed to parse DR status, retrying', {
                parsedStatus,
            });
            await sleep(1000);
            continue;
        }

        if (target === 'sink') {
            phase = parsedStatus.sink.crStatus.phase;
        } else {
            phase = parsedStatus.source.crStatus.phase;
        }

        world.logger.debug('current phase', {
            phase,
            target,
        });

        if (phase === state) {
            return true;
        }
        await sleep(1000);
    }

    return false;
}

const installTimeout = 360000;
Given('a DR installed', { timeout: installTimeout + 2000 }, async function (this: Zenko) {
    const { credentials } = Zenko.getAccount(this.parameters.AccountName);
    await this.kubernetesClient.replaceSecret('default', 'drctl-s3-creds', {
        accessKey: credentials.accessKeyId,
        secretAccessKey: credentials.secretAccessKey,
    });

    // Timeout is set to 1 second less than the cucumber
    // timeout to see the command timeout instead of the step timeout

    await installPRA(this, undefined, `${(installTimeout - 1000).toString()}ms`);
    return;
});

Then('the DR sink should be in phase {string}', { timeout: 360000 }, async function (this: Zenko, state: string) {
    let targetPhase;
    switch (state) {
        case 'New':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhaseNew;
            break;
        case 'Bootstrap:Waiting':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhaseBootstrapWaiting;
            break;
        case 'Bootstrap:Receiving':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhaseBootstrapReceiving;
            break;
        case 'Bootstrap:Failed':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhaseBootstrapFailed;
            break;
        case 'Running':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhaseRunning;
            break;
        case 'Paused':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhasePaused;
            break;
        case 'Failover':
            targetPhase = ZenkoDrSinkPhases.ZenkoDRSinkPhaseFailover;
            break;
        default:
            throw new Error(`Unknown state ${state}`);
    }

    const res = await waitForPhase(this, 'sink', targetPhase);
    assert(res);
});

Then('the DR source should be in phase {string}', { timeout: 360000 }, async function (this: Zenko, state: string) {
    let targetPhase;
    switch (state) {
        case 'New':
            targetPhase = ZenkoDrSourcePhases.ZenkoDRSourcePhaseNew;
            break;
        case 'Bootstrap:Waiting':
            targetPhase = ZenkoDrSourcePhases.ZenkoDRSourcePhaseBootstrapWaiting;
            break;
        case 'Bootstrap:Sending':
            targetPhase = ZenkoDrSourcePhases.ZenkoDRSourcePhaseBootstrapSending;
            break;
        case 'Bootstrap:Failed':
            targetPhase = ZenkoDrSourcePhases.ZenkoDRSourcePhaseBootstrapFailed;
            break;
        case 'Running':
            targetPhase = ZenkoDrSourcePhases.ZenkoDRSourcePhaseRunning;
            break;
        case 'Paused':
            targetPhase = ZenkoDrSourcePhases.ZenkoDRSourcePhasePaused;
            break;
        default:
            throw new Error(`Unknown state ${state}`);
    }

    const res = await waitForPhase(this, 'source', targetPhase);
    assert(res);
});

Then(
    'object {string} should {string} be {string} and have the storage class {string} on {string} site',
    { timeout: 360000 },
    async function (
        this: Zenko,
        objName: string,
        isVerb: string,
        objectTransitionStatus: string,
        storageClass: string,
        site: string,
    ) {
        useSiteIdentity(this, site);
        try {
            await verifyObjectLocation.call(this, objName, objectTransitionStatus, storageClass);
            if (isVerb === 'not') {
                throw new Error(`Object ${objName} should not be ${objectTransitionStatus}`);
            }
        } catch (err) {
            if (isVerb !== 'not') {
                throw err;
            }
            assert(err);
        }
    },
);

When(
    'the DATA_ACCESSOR user tries to perform PutObject on {string} site',
    { timeout: 5 * 60 * 1000 },
    async function (this: Zenko, site: string) {
        this.addToSaved('accountName', this.parameters.AccountName);

        // At this point, the role may take some time to be propagated
        // so, tolerate up to 5m of retries
        let conditionOk = false;
        while (!conditionOk) {
            try {
                await this.setupEntity(EntityType.DATA_ACCESSOR, siteOf(site));
                conditionOk = true;
            } catch (err) {
                this.logger.error('Failed to setup entity', { err });
            }
            if (!conditionOk) {
                await sleep(1000);
            }
        }

        await putObject(this);
    },
);

const volumeTimeout = 60000;
Then('the kafka DR volume exists', { timeout: volumeTimeout + 2000 }, async function (this: Zenko) {
    const volumeClaim = await this.kubernetesClient.getPVCFromLabel('kafka_cr', 'end2end-pra-sink-base-queue');
    this.logger.debug('kafka volume claim', { volumeClaim });
    assert(volumeClaim);
    const volume = await this.zenkoDrCtl?.volumeGet({
        volumeName: volumeClaim.spec?.volumeName,
        timeout: `${volumeTimeout.toString()}ms`,
    });
    this.logger.debug('kafka volume from drctl', { volume });
    assert(volume);
    const volumeParsed = safeJsonParse<{ 'volume phase': string; 'volume name': string }>(volume);
    if (!volumeParsed.ok) {
        throw new Error('Failed to parse volume');
    }
    assert(volumeParsed.result!['volume phase'] === 'Bound');
});

Then('prometheus should scrap federated metrics from DR sink', { timeout: 180000 }, async function (this: Zenko) {
    const prom = new PrometheusDriver({
        endpoint: this.parameters.PrometheusEndpoint,
        baseURL: '/api/v1',
    });

    for (;;) {
        const t = Date.now();
        const metrics = await prom.series('{drSinkInstance="end2end-pra-sink"}', t - 60 * 1000, t);
        if (metrics.length > 0) {
            break;
        }

        await sleep(1000);
    }
});

const failoverTimeout = 360000;
When('I request the failover state for the DR', { timeout: failoverTimeout + 2000 }, async function (this: Zenko) {
    await this.zenkoDrCtl?.failover({
        sinkZenkoDrNamespace: 'default',
        sinkZenkoDrInstance: 'end2end-pra-sink',
        wait: true,
        timeout: `${failoverTimeout.toString()}ms`,
    });
});

const failbackTimeout = 360000;
When('I resume operations for the DR', { timeout: failbackTimeout + 2000 }, async function (this: Zenko) {
    await this.zenkoDrCtl?.failback({
        sinkZenkoDrNamespace: 'default',
        sinkZenkoDrInstance: 'end2end-pra-sink',
        wait: true,
        timeout: `${failbackTimeout.toString()}ms`,
    });
});

const pauseTimeout = 360000;
When('I pause the DR', { timeout: pauseTimeout + 2000 }, async function (this: Zenko) {
    await this.zenkoDrCtl?.replicationPause({
        sourceZenkoDrInstance: 'end2end-source',
        sinkZenkoDrInstance: 'end2end-pra-sink',
        sinkZenkoDrNamespace: 'default',
        sourceZenkoDrNamespace: 'default',
        wait: true,
        timeout: `${pauseTimeout.toString()}ms`,
    });
});

const resumeTimeout = 360000;
When('I resume the DR', { timeout: resumeTimeout + 2000 }, async function (this: Zenko) {
    await this.zenkoDrCtl?.replicationResume({
        sourceZenkoDrInstance: 'end2end-source',
        sinkZenkoDrInstance: 'end2end-pra-sink',
        sinkZenkoDrNamespace: 'default',
        sourceZenkoDrNamespace: 'default',
        wait: true,
        timeout: `${pauseTimeout.toString()}ms`,
    });
});

const uninstallTimeout = 360000;
When('I uninstall DR', { timeout: uninstallTimeout + 2000 }, async function (this: Zenko) {
    await this.zenkoDrCtl?.uninstall({
        sourceZenkoDrInstance: 'end2end-source',
        sinkZenkoDrInstance: 'end2end-pra-sink',
        sinkZenkoDrNamespace: 'default',
        sourceZenkoDrNamespace: 'default',
        wait: true,
        timeout: `${uninstallTimeout.toString()}ms`,
    });
});

Then('the DR custom resources should be deleted', { timeout: 360000 }, async function (this: Zenko) {
    const drSource = await getDRSource(this);
    const drSink = await getDRSink(this);

    assert(!drSource);
    assert(!drSink);
});

Given('access keys for the replicated account', { timeout: 360000 }, async function (this: Zenko) {
    const sinkAdmin = Zenko.vaultAdmin(Site.DR);
    // The account is the one from the source cluster: it replaces the sink account
    // after the bootstrap phases
    const targetAccount = this.parameters.AccountName;

    let account;
    let remaining = constants.MAX_ACCOUNT_CHECK_RETRIES;
    account = await sinkAdmin.getAccount(targetAccount);
    while (!account && remaining > 0) {
        await sleep(500);
        account = await sinkAdmin.getAccount(targetAccount);
        remaining--;
    }
    assert(account);

    const credentials = await sinkAdmin.generateAccountAccessKey(targetAccount);

    Zenko.saveAccount(`${targetAccount}-replicated`, credentials, Site.DR);
});

When(
    'i restore object {string} for {int} days on {string} site',
    async function (this: Zenko, objectName: string, days: number, site: string) {
        useSiteIdentity(this, site);
        await restoreObject.call(this, objectName, days);
    },
);

Given('a {string} bucket on {string} site', async function (this: Zenko, versioning: string, site: string) {
    useSiteIdentity(this, site);
    await createUniqueBucket(this, versioning);
});

When('i delete object {string} on {string} site', async function (this: Zenko, objectName: string, site: string) {
    await this.clientsOf(siteAccount(this, site)).s3.send(
        new DeleteObjectCommand({
            Bucket: this.getSaved<string>('bucketName'),
            Key: objectName,
            VersionId: this.getLatestObjectVersion(objectName) || undefined,
        }),
    );
});

When(
    'i overwrite object {string} with {int} bytes on {string} site',
    async function (this: Zenko, objectName: string, sizeBytes: number, site: string) {
        useSiteIdentity(this, site);
        const result = await putObject(this, objectName, undefined, sizeBytes);
        assert.ifError(result.error);
    },
);

Then(
    'object {string} should {string} exist on {string} site',
    { timeout: 360000 },
    async function (this: Zenko, objectName: string, isVerb: string, site: string) {
        const shouldExist = isVerb !== 'not';
        const timeout = 300000;
        const start = Date.now();

        // the head carries no version id, so a master left behind by a deletion
        // that did not replicate keeps answering it
        while (Date.now() - start < timeout) {
            const res = await headObjectOnSite(this, objectName, site);
            throwUnlessMissing(res, objectName);

            const exists = !res.error;
            if (exists === shouldExist) {
                return;
            }

            await sleep(1000);
        }

        assert.fail(`object "${objectName}" should ${shouldExist ? '' : 'not '}exist on the ${site} site`);
    },
);

Then(
    'object {string} should have the last written etag on {string} site',
    { timeout: 360000 },
    async function (this: Zenko, objectName: string, site: string) {
        const expected = this.getSaved<string>('objectETag');
        assert(expected, 'no write saved an etag to compare against');

        const timeout = 300000;
        const start = Date.now();
        let seen;

        while (Date.now() - start < timeout) {
            const res = await headObjectOnSite(this, objectName, site);
            throwUnlessMissing(res, objectName);
            if (!res.error) {
                seen = res.data?.ETag;
                if (seen?.replace(/"/g, '') === expected.replace(/"/g, '')) {
                    return;
                }
            }

            await sleep(1000);
        }

        assert.fail(`object "${objectName}" carries etag ${seen} on the ${site} site, expected ${expected}`);
    },
);
