import { IWorldOptions, World, setWorldConstructor } from '@cucumber/cucumber';
import { DLQMessage, dlqKey } from 'steps/utils/kafka';
import axios, { AxiosRequestConfig, AxiosResponse, Method } from 'axios';
import { S3Client } from '@aws-sdk/client-s3';
import {
    AttachUserPolicyCommand,
    CreateAccessKeyCommand,
    CreatePolicyCommand,
    CreateRoleCommand,
    CreateUserCommand,
    GetRoleCommand,
    IAMClient,
} from '@aws-sdk/client-iam';
import { AssumeRoleCommand, AssumeRoleWithWebIdentityCommand, Credentials, STSClient } from '@aws-sdk/client-sts';
import { aws4Interceptor } from 'aws4-axios';
import { runOnceAcrossWorkers } from 'common/WorkerCoordination';
import Werelogs from 'werelogs';
import { Logger } from 'cli-testing';

import { sleep, randomString, isAccessKeys } from '../common/utils';
import constants from '../common/constants';
import AzureClient from 'clients/azure';
import { BackbeatRoutesClient, BucketQuotaClient } from '@scality/cloudserverclient';
import { AwsClients } from 'clients/aws';
import { AwsCredentialIdentity } from '@aws-sdk/types';
import { ApiError, ApiResult } from 'common/result';
import { VaultClient } from 'clients/vault';
import { KubernetesClient } from 'clients/k8s';
import ZenkoDrctl from 'steps/dr/drctl';
import assert from 'assert';

interface ServiceUsersCredentials {
    accessKey: string;
    secretKey: string;
}

export enum Site {
    PRIMARY = 'primary',
    DR = 'dr',
}

// An account, signing with its own access keys
export interface AccountIdentity {
    kind: 'account';
    name: string;
    credentials: AwsCredentialIdentity;
    site: Site;
}

// An IAM user of an account
export interface UserIdentity {
    kind: 'user';
    name: string;
    accountName: string;
    credentials: AwsCredentialIdentity;
    site: Site;
}

// A session of a role of an account
export interface RoleIdentity {
    kind: 'role';
    // Name of the role
    name: string;
    accountName: string;
    credentials: AwsCredentialIdentity;
    // ARN of the session, for a Keycloak user's session
    arn?: string;
    site: Site;
}

// Who the requests are signed as
export type Identity = AccountIdentity | UserIdentity | RoleIdentity;

export function accountNameOf(identity: Identity): string {
    return identity.kind === 'account' ? identity.name : identity.accountName;
}

function roleSession(name: string, accountName: string, site: Site, session: Credentials): RoleIdentity {
    return {
        kind: 'role',
        name,
        accountName,
        site,
        credentials: {
            accessKeyId: session.AccessKeyId!,
            secretAccessKey: session.SecretAccessKey!,
            sessionToken: session.SessionToken,
        },
    };
}

// Zenko entities
export enum EntityType {
    ACCOUNT = 'ACCOUNT',
    IAM_USER = 'IAM_USER',
    STORAGE_MANAGER = 'STORAGE_MANAGER',
    STORAGE_ACCOUNT_OWNER = 'STORAGE_ACCOUNT_OWNER',
    DATA_CONSUMER = 'DATA_CONSUMER',
    DATA_ACCESSOR = 'DATA_ACCESSOR',
    ASSUME_ROLE_USER = 'ASSUME_ROLE_USER',
    ASSUME_ROLE_USER_CROSS_ACCOUNT = 'ASSUME_ROLE_USER_CROSS_ACCOUNT',
}

export interface ZenkoWorldParameters {
    subdomain: string;
    ssl: boolean;
    port: string;
    AdminAccessKey: string;
    AdminSecretKey: string;
    AccountName: string;
    AccountAccessKey: string;
    AccountSecretKey: string;
    DRAdminAccessKey?: string;
    DRAdminSecretKey?: string;
    DRSubdomain?: string;
    VaultAuthHost: string;
    NotificationDestination: string;
    NotificationDestinationTopic: string;
    NotificationDestinationAlt: string;
    NotificationDestinationTopicAlt: string;
    NotificationDestinationPlain: string;
    NotificationDestinationTopicPlain: string;
    NotificationDestinationScram: string;
    NotificationDestinationTopicScram: string;
    KafkaExternalIps: string;
    KafkaHosts: string;
    KafkaAuthHosts: string;
    PrometheusService: string;
    PrometheusEndpoint: string;
    KeycloakUsername: string;
    KeycloakPassword: string;
    KeycloakHost: string;
    KeycloakPort: string;
    KeycloakRealm: string;
    KeycloakClientId: string;
    KeycloakGrantType: string;
    StorageManagerUsername: string;
    StorageAccountOwnerUsername: string;
    DataConsumerUsername: string;
    DataAccessorUsername: string;
    ServiceUsersCredentials: string;
    KeycloakTestPassword: string;
    AzureAccountName: string;
    AzureAccountKey: string;
    AzureArchiveContainer: string;
    AzureArchiveContainer2: string;
    AzureArchiveAccessTier: string;
    AzureArchiveManifestTier: string;
    AzureArchiveQueue: string;
    TimeProgressionFactor: number;
    KafkaDeadLetterQueueTopic: string;
    KafkaObjectTaskTopic: string;
    KafkaGCRequestTopic: string;
    InstanceID: string;
    BackbeatApiHost: string;
    BackbeatApiPort: string;
    KafkaCleanerInterval: string;
    SorbetdRestoreTimeout: string;
    UtilizationServiceHost: string;
    UtilizationServicePort: string;
    JaegerQueryEndpoint: string;
    KubeconfigPath: string;
    [key: string]: unknown;
}

/**
 * Cucumber custom World implementation to support Zenko.
 * This World is responsible for AWS CLI calls.
 * Shared between all tests (S3, IAM, STS).
 */
export default class Zenko extends World<ZenkoWorldParameters> {
    private result: ApiResult = {};

    // Overrides of the S3/IAM/STS endpoint protocol and port, set by the HTTPS switch
    // of a scenario
    private endpointOverride: { https: boolean; port: string } | null = null;

    private saved: Record<string, unknown> = {};

    // Identity the requests of the scenario are signed with, set by the Before hook
    private currentIdentity!: Identity;

    // Account of the scenario, set by the Before hook
    private _defaultAccount!: AccountIdentity;

    public get defaultAccount(): AccountIdentity {
        return this._defaultAccount;
    }

    public readonly entities: Identity[] = [];

    public zenkoDrCtl: ZenkoDrctl | null = null;

    // Set by init
    private static vaultAdminPrimary: VaultClient;
    private static vaultAdminDR: VaultClient | null = null;

    // Identities the scenarios of the worker share. The IAM users and role sessions a
    // scenario creates for itself stay on its World, as its entities.
    private static accounts = new Map<string, AccountIdentity>();
    private static serviceUsers = new Map<string, UserIdentity>();
    // Role sessions of the Keycloak users, by <site>:<account>_<username>
    private static webIdentitySessions = new Map<string, RoleIdentity>();

    private static initialized = false;

    private static awsClients = new Map<string, AwsClients>();

    private _azureClient: AzureClient | null = null;

    public get azureClient(): AzureClient {
        if (!this._azureClient) {
            this._azureClient = new AzureClient({
                accountName: this.parameters.AzureAccountName,
                accountKey: this.parameters.AzureAccountKey,
            });
        }
        return this._azureClient;
    }

    private _kubernetesClient: KubernetesClient | null = null;

    public get kubernetesClient(): KubernetesClient {
        if (!this._kubernetesClient) {
            this._kubernetesClient = new KubernetesClient(this.logger, this.parameters.KubeconfigPath);
        }
        return this._kubernetesClient;
    }

    public logger: Werelogs.RequestLogger = new Werelogs.Logger('CTST').newRequestLogger();

    // Keyed by dlqKey(op, bucketName, objectKey). Array per key handles
    // Kafka at-least-once delivery and retries of the same object.
    static readonly dlqBuffer = new Map<string, DLQMessage[]>();

    static addToDLQBuffer(msg: DLQMessage): void {
        const key = dlqKey(msg.op, msg.bucketName, msg.objectKey);
        const list = Zenko.dlqBuffer.get(key) ?? [];
        list.push(msg);
        Zenko.dlqBuffer.set(key, list);
    }

    /**
     * @constructor
     * @param {Object} options - parameters provided as a CLI parameter when running the tests
     */
    constructor(options: IWorldOptions<ZenkoWorldParameters>) {
        super(options);
        Logger.createLogger(this);
    }

    private static createVaultAdmin(
        parameters: ZenkoWorldParameters,
        subdomain: string,
        accessKeyId: string,
        secretAccessKey: string,
    ): VaultClient {
        return new VaultClient({
            host: `iam.${subdomain}`,
            port: Number(parameters.port),
            https: parameters.ssl,
            credentials: { accessKeyId, secretAccessKey },
        });
    }

    // Vault admin client of a site, the primary one by default
    static vaultAdmin(site = Site.PRIMARY): VaultClient {
        if (site === Site.PRIMARY) {
            return Zenko.vaultAdminPrimary;
        }
        if (!Zenko.vaultAdminDR) {
            throw new Error('No Vault admin client for the DR site');
        }
        return Zenko.vaultAdminDR;
    }

    // Makes the account available to the next steps and scenarios of the worker, by its name
    static saveAccount(name: string, credentials: AwsCredentialIdentity, site: Site): AccountIdentity {
        const account: AccountIdentity = { kind: 'account', name, credentials, site };
        Zenko.accounts.set(name, account);
        return account;
    }

    static findAccount(name: string): AccountIdentity | undefined {
        return Zenko.accounts.get(name);
    }

    static getAccount(name: string): AccountIdentity {
        const account = Zenko.accounts.get(name);
        if (!account) {
            throw new Error(`Unknown account "${name}"`);
        }
        return account;
    }

    static getServiceUser(name: string): UserIdentity {
        const user = Zenko.serviceUsers.get(name);
        if (!user) {
            throw new Error(`Unknown service user "${name}"`);
        }
        return user;
    }

    /**
     * Sets up an identity of the given type as the entity of the scenario, and signs
     * the next requests as it
     * @param {string} entityType - an EntityType
     * @param {Site} site - site of a Keycloak user's session
     * @returns {Identity} the identity set up
     */
    async setupEntity(entityType: string, site = Site.PRIMARY): Promise<Identity> {
        this.addToSaved('identityType', entityType);

        switch (entityType) {
            case EntityType.ACCOUNT:
                return this.createAccount();
            case EntityType.IAM_USER:
                return this.prepareIamUser();
            case EntityType.STORAGE_MANAGER:
                return this.prepareARWWI(
                    this.parameters.StorageManagerUsername || 'storage_manager',
                    'storage-manager-role',
                    this.parameters.KeycloakTestPassword,
                    site,
                );
            case EntityType.STORAGE_ACCOUNT_OWNER:
                return this.prepareARWWI(
                    this.parameters.StorageAccountOwnerUsername || 'storage_account_owner',
                    'storage-account-owner-role',
                    this.parameters.KeycloakTestPassword,
                    site,
                );
            case EntityType.DATA_CONSUMER:
                return this.prepareARWWI(
                    this.parameters.DataConsumerUsername || 'data_consumer',
                    'data-consumer-role',
                    this.parameters.KeycloakTestPassword,
                    site,
                );
            case EntityType.DATA_ACCESSOR:
                return this.prepareARWWI(
                    this.parameters.DataAccessorUsername || 'data_accessor',
                    'data-accessor-role',
                    this.parameters.KeycloakTestPassword,
                    site,
                );
            case EntityType.ASSUME_ROLE_USER:
                return this.prepareAssumeRole(false);
            case EntityType.ASSUME_ROLE_USER_CROSS_ACCOUNT:
                return this.prepareAssumeRole(true);
            default:
                throw new Error(`Unknown entity type "${entityType}"`);
        }
    }

    /**
     * Creates an assumed role session using a web identity from the IDP with a
     * duration of 12 hours.
     * @param {string} ARWWIName - IDP username of the current STS session
     * @param {string} ARWWITargetRole - role to assume. The first role returned
     * by GetRolesForWebIdentity matching this name will be dynamically chosen
     * @param {string} ARWWIPassword - IDP password of the current STS session
     * @param {Site} site - site to assume the role on, with its Vault and STS
     * @returns {RoleIdentity} the role session
     */
    async prepareARWWI(
        ARWWIName: string,
        ARWWITargetRole: string,
        ARWWIPassword: string,
        site = Site.PRIMARY,
    ): Promise<RoleIdentity> {
        const accountName = this.getSaved<string>('accountName') || this.currentAccountName;
        const sessionKey = `${site}:${accountName}_${ARWWIName}`;
        this.logger.debug('preparing ARWWI', {
            accountName,
            sessionKey,
        });
        const admin = Zenko.vaultAdmin(site);

        let session = Zenko.webIdentitySessions.get(sessionKey);
        if (!session) {
            const webIdentityToken = await this.getWebIdentityToken(
                ARWWIName,
                ARWWIPassword || '123',
                this.parameters.KeycloakHost || 'keycloak.zenko.local',
                this.parameters.KeycloakPort || '80',
                `/auth/realms/${this.parameters.KeycloakRealm || 'zenko'}/protocol/openid-connect/token`,
                this.parameters.KeycloakClientId || constants.K_CLIENT,
                this.parameters.KeycloakGrantType || 'password',
            );
            if (!webIdentityToken) {
                throw new Error('Error when trying to get a WebIdentity token.');
            }
            // Getting account ID
            const account = await admin.getAccount(accountName);
            this.logger.debug('Got account', account);

            // Getting roles with GetRolesForWebIdentity
            // Get the first role with the storage-manager-role name
            let roleArn: string | undefined = '';
            let callNumber = 1;
            let nextMarker: string | undefined;
            do {
                const GRFWIResponse = await admin.getRolesForWebIdentity(webIdentityToken, nextMarker);

                this.logger.debug('getting roles for web identity', {
                    data: GRFWIResponse.data,
                    callNumber,
                });

                GRFWIResponse.data.Accounts.forEach(_account => {
                    roleArn =
                        _account.Roles.find(role => role.Arn.includes(ARWWITargetRole) && role.Arn.includes(account.id))
                            ?.Arn || roleArn;
                });

                if (roleArn) {
                    break;
                }

                nextMarker = GRFWIResponse.data.IsTruncated ? GRFWIResponse.data.Marker : undefined;
                callNumber++;
                await sleep(500);
            } while (callNumber < 100);

            // Ensure we can assume at least one role
            if (!roleArn) {
                this.logger.error('No role found for web identity', {
                    accountName,
                    ARWWIName,
                    ARWWITargetRole,
                    account,
                    callNumber,
                    nextMarker,
                });
                throw new Error('Error when trying to list roles for web identity.');
            }

            // Assume the role on the STS of the site, and save the credentials. The request
            // isn't signed, so the credentials of its client don't matter.
            const ARWWI = await this.awsClientsFor(this.credentials, site).sts.send(
                new AssumeRoleWithWebIdentityCommand({
                    RoleArn: roleArn,
                    WebIdentityToken: webIdentityToken,
                    RoleSessionName: `cucumber-web-identity-${randomString()}`,
                    DurationSeconds: constants.STS_DURATION_SECONDS,
                }),
            );
            this.logger.debug('Assumed role with web identity', ARWWI);

            const extractedCredentials = ARWWI.Credentials;

            if (!extractedCredentials) {
                throw new Error('Error when trying to assume role with web identity: no credential');
            }

            session = {
                kind: 'role',
                // The role name ends the role ARN, after its path
                name: roleArn.substring(roleArn.lastIndexOf('/') + 1),
                accountName,
                credentials: {
                    accessKeyId: extractedCredentials.AccessKeyId!,
                    secretAccessKey: extractedCredentials.SecretAccessKey!,
                    sessionToken: extractedCredentials.SessionToken,
                },
                arn: ARWWI.AssumedRoleUser?.Arn,
                site,
            };
            Zenko.webIdentitySessions.set(sessionKey, session);
        }
        this.addToSaved('identityArn', session.arn);
        this.useIdentity(session);
        this.addEntity(session);
        return session;
    }

    /**
     * HTTP client to request JWT token given the username and password.
     *
     * @param {string} username - username of user requesting token
     * @param {string} password - password of user requesting token
     * @param {string} host - host URL of keycloak service
     * @param {number} port - port of keycloak service
     * @param {string} path - path of keycloak service authentication API
     * @param {string} clientId - id of the client of the user
     * @param {string} grantType - grant of the user
     * @returns {string} the OIDC token
     */
    async getWebIdentityToken(
        username: string,
        password: string,
        host: string,
        port: string,
        path: string,
        clientId: string,
        grantType: string,
    ): Promise<string> {
        const baseUrl = this.parameters.ssl === false ? 'http://' : 'https://';
        const data = new URLSearchParams({
            username,
            password,
            // eslint-disable-next-line camelcase
            client_id: clientId,
            // eslint-disable-next-line camelcase
            grant_type: grantType,
        }).toString();
        const config: AxiosRequestConfig = {
            method: 'post',
            url: `${baseUrl}${host}:${port}${path}`,
            headers: {
                'Content-Type': 'application/x-www-form-urlencoded',
            },
            data,
        };
        try {
            const result: AxiosResponse = await axios(config);
            return (result.data as { access_token: string }).access_token;
        } catch (error) {
            throw new Error(`Error when trying to get a WebIdentity token: ${(error as Error).message}`, {
                cause: error,
            });
        }
    }

    async createAccount(name?: string, force?: boolean): Promise<AccountIdentity> {
        const accountName =
            name || this.getSaved<string>('accountName') || `${constants.ACCOUNT_NAME}${randomString()}`;
        const existing = Zenko.findAccount(accountName);
        if (existing && !force) {
            this.useIdentity(existing);
            this.addEntity(existing);
            return existing;
        }

        await Zenko.vaultAdmin().createAccount(accountName);
        const credentials = await Zenko.vaultAdmin().generateAccountAccessKey(accountName);
        const account = Zenko.saveAccount(accountName, credentials, Site.PRIMARY);
        this.useDefaultAccount(account);
        this.addEntity(account);
        return account;
    }

    async deleteAccount(name: string) {
        if (!name) {
            throw new Error('No account name provided');
        }
        await Zenko.vaultAdmin().deleteAccount(name);
    }

    /**
     * Creates an assumed role session with a duration of 12 hours.
     * @param {boolean} crossAccount - If true, the role will be assumed cross account.
     * @returns {RoleIdentity} the role session
     */
    async prepareAssumeRole(crossAccount = false): Promise<RoleIdentity> {
        const account = this.defaultAccount;

        // Creating a role to assume
        const roleName = `${account.name}${constants.ROLE_NAME_TEST}${randomString()}`;
        this.addToSaved('roleName', roleName);
        const roleArnToAssume = (
            await this.clientsOf(account).iam.send(
                new CreateRoleCommand({
                    RoleName: roleName,
                    AssumeRolePolicyDocument: constants.assumeRoleTrustPolicy,
                }),
            )
        ).Role?.Arn;
        if (!roleArnToAssume) {
            throw new Error(`Error when trying to create role ${roleName}`);
        }

        // The user who assumes the role is in the account of the scenario, or in a second
        // account for a cross-account AssumeRole
        let userAccount = account;
        if (crossAccount) {
            const account2 = await Zenko.vaultAdmin().createAccount(`${constants.ACCOUNT_NAME}${randomString()}`);
            const account2Credentials = await Zenko.vaultAdmin().generateAccountAccessKey(account2.account.name);
            userAccount = Zenko.saveAccount(account2.account.name, account2Credentials, Site.PRIMARY);
            this.addToSaved('crossAccountName', account2.account.name);
        }
        const { iam } = this.clientsOf(userAccount);

        // Creating the user
        const userName = `${userAccount.name}${constants.USER_NAME_TEST}${randomString()}`;
        await iam.send(new CreateUserCommand({ UserName: userName }));

        // Creating a policy to allow it to AssumeRole, and attaching it to the user
        const assumeRolePolicyArn = (
            await iam.send(
                new CreatePolicyCommand({
                    PolicyName: `${userAccount.name}${constants.POLICY_NAME_TEST}${randomString()}`,
                    PolicyDocument: constants.assumeRolePolicy,
                }),
            )
        ).Policy?.Arn;
        await iam.send(new AttachUserPolicyCommand({ UserName: userName, PolicyArn: assumeRolePolicyArn }));

        // Creating credentials for the user
        const userCredentials = (await iam.send(new CreateAccessKeyCommand({ UserName: userName }))).AccessKey;
        if (!userCredentials) {
            throw new Error('Error when trying to create access key for user');
        }
        const user: UserIdentity = {
            kind: 'user',
            name: userName,
            accountName: userAccount.name,
            credentials: {
                accessKeyId: userCredentials.AccessKeyId!,
                secretAccessKey: userCredentials.SecretAccessKey!,
            },
            site: userAccount.site,
        };

        // Assuming the role as the user
        const res = (
            await this.clientsOf(user).sts.send(
                new AssumeRoleCommand({
                    RoleArn: roleArnToAssume,
                    RoleSessionName: `cucumber-assume-role-${randomString()}`,
                    DurationSeconds: constants.STS_DURATION_SECONDS,
                }),
            )
        ).Credentials;

        if (!res) {
            throw new Error('Error when trying to assume role');
        }

        // The role is in the account of the scenario, even when assumed from another one
        const role = roleSession(roleName, account.name, user.site, res);
        this.addToSaved('identityArn', roleArnToAssume);
        this.useIdentity(role);
        this.addEntity(role);
        return role;
    }

    /**
     * Creates an assumed role session as service user with a duration of 12 hours.
     * @Param {string} serviceUserName - The name of the service user to be used,
     * @Param {string} roleName - the role name to assume.
     * @Param {string} internal - if true, target role is attached to an internal account
     * @returns {RoleIdentity} the role session
     */
    async prepareServiceUser(serviceUserName: string, roleName: string, internal = false): Promise<RoleIdentity> {
        let roleArnToAssume: string | undefined;
        // Getting the role to assume
        if (internal) {
            const accountId = constants.INTERNAL_SERVICES_ACCOUNT_ID;
            roleArnToAssume = `arn:aws:iam::${accountId}:role/scality-internal/${roleName}`;
        } else {
            roleArnToAssume = (
                await this.clientsOf(this.defaultAccount).iam.send(new GetRoleCommand({ RoleName: roleName }))
            ).Role?.Arn;
            if (!roleArnToAssume) {
                throw new Error(`Failed to extract role ARN for ${roleName}`);
            }
        }

        // Assuming the role as the service user
        const serviceUser = Zenko.getServiceUser(serviceUserName);
        const res = (
            await this.clientsOf(serviceUser).sts.send(
                new AssumeRoleCommand({
                    RoleArn: roleArnToAssume,
                    RoleSessionName: `cucumber-service-user-${randomString()}`,
                    DurationSeconds: constants.STS_DURATION_SECONDS,
                }),
            )
        ).Credentials;

        if (!res) {
            throw new Error(`Error when trying to assume role ${roleArnToAssume} as service user ${serviceUserName}`);
        }

        const role = roleSession(roleName, this.defaultAccount.name, serviceUser.site, res);
        this.useIdentity(role);
        this.addEntity(role);
        return role;
    }

    /**
     * Sets up what the scenarios of a worker share, once per worker: the Vault admin and
     * the account of each site, the account of the tests, and the service users
     * @param {Object.<string,*>} parameters - the client-provided parameters
     * @returns {undefined}
     */
    static async init(parameters: ZenkoWorldParameters, logger: Werelogs.RequestLogger) {
        if (Zenko.initialized) {
            return;
        }
        logger.debug('Initializing Zenko', {
            parameters,
        });

        // The test account of each site with a Vault admin
        const siteAccounts: [Site, string][] = [];
        if (parameters.AdminAccessKey && parameters.AdminSecretKey) {
            Zenko.vaultAdminPrimary = Zenko.createVaultAdmin(
                parameters,
                parameters.subdomain,
                parameters.AdminAccessKey,
                parameters.AdminSecretKey,
            );
            siteAccounts.push([Site.PRIMARY, parameters.AccountName]);
        }
        if (parameters.DRAdminAccessKey && parameters.DRAdminSecretKey && parameters.DRSubdomain) {
            Zenko.vaultAdminDR = Zenko.createVaultAdmin(
                parameters,
                parameters.DRSubdomain,
                parameters.DRAdminAccessKey,
                parameters.DRAdminSecretKey,
            );
            siteAccounts.push([Site.DR, `dr${parameters.AccountName}`]);
        }

        if (parameters.ServiceUsersCredentials) {
            const serviceUsers = JSON.parse(parameters.ServiceUsersCredentials) as Record<
                string,
                ServiceUsersCredentials
            >;
            for (const [name, { accessKey, secretKey }] of Object.entries(serviceUsers)) {
                Zenko.serviceUsers.set(name, {
                    kind: 'user',
                    name,
                    accountName: parameters.AccountName,
                    credentials: { accessKeyId: accessKey, secretAccessKey: secretKey },
                    site: Site.PRIMARY,
                });
            }
        }

        if (parameters.AccountName && parameters.AccountAccessKey) {
            Zenko.saveAccount(
                parameters.AccountName,
                { accessKeyId: parameters.AccountAccessKey, secretAccessKey: parameters.AccountSecretKey },
                Site.PRIMARY,
            );
        }

        // Create the test account of each site, and generate access keys for it
        for (const [site, accountName] of siteAccounts) {
            const admin = Zenko.vaultAdmin(site);
            assert(accountName, `Account name is not defined for site ${site}`);
            logger.debug('Initializing account for Zenko site', {
                site,
                accountName,
            });

            if (!Zenko.findAccount(accountName)) {
                await runOnceAcrossWorkers({ lockName: `account-init-${accountName}`, logger }, async () => {
                    await admin.createAccount(accountName);
                });
                // Waiting until the account exists, in case of parallel mode.
                let remaining = constants.MAX_ACCOUNT_CHECK_RETRIES;
                let account = await admin.getAccount(accountName);
                while (!account && remaining > 0) {
                    await sleep(500);
                    account = await admin.getAccount(accountName);
                    remaining--;
                }
                if (!account) {
                    throw new Error(`Account ${accountName} not found in site ${site}.`);
                }

                // Account was found, generate access keys for it
                const accessKeys = await admin.generateAccountAccessKey(accountName);
                if (!isAccessKeys(accessKeys)) {
                    throw new Error(`Failed to generate account access keys for site ${site}`);
                }
                logger.debug('Adding account identity', { accountName });
                Zenko.saveAccount(accountName, accessKeys, site);
            }
        }

        const accountName = parameters.AccountName;
        if (!Zenko.findAccount(accountName)) {
            const accessKeys = await Zenko.vaultAdmin().generateAccountAccessKey(accountName);
            if (!isAccessKeys(accessKeys)) {
                throw new Error(`Failed to generate account access keys for account ${accountName}`);
            }
            Zenko.saveAccount(accountName, accessKeys, Site.PRIMARY);
        }

        Zenko.initialized = true;
    }

    /**
     * Creates an IAM user with policy and access keys to be used in the tests.
     * The IAM user is cached for future tests to reduce the overall test suite
     * duration.
     * @returns {UserIdentity} the IAM user
     */
    async prepareIamUser(): Promise<UserIdentity> {
        const userName = `iamusertest${randomString()}`;
        this.addToSaved('userName', userName);
        const { iam } = this.clientsOf(this.defaultAccount);
        const user = (await iam.send(new CreateUserCommand({ UserName: userName }))).User;
        const credentials = (await iam.send(new CreateAccessKeyCommand({ UserName: userName }))).AccessKey;

        if (!credentials) {
            throw new Error('Error when trying to create access key for user');
        }

        const iamUser: UserIdentity = {
            kind: 'user',
            name: userName,
            accountName: this.defaultAccount.name,
            credentials: {
                accessKeyId: credentials.AccessKeyId!,
                secretAccessKey: credentials.SecretAccessKey!,
            },
            site: this.defaultAccount.site,
        };
        this.addToSaved('identityArn', user?.Arn);
        this.useIdentity(iamUser);
        this.addEntity(iamUser);
        return iamUser;
    }

    // Signs the next requests of the scenario as this identity
    useIdentity(identity: Identity) {
        this.logger.debug('Using identity', {
            kind: identity.kind,
            name: identity.name,
            accountName: accountNameOf(identity),
        });
        this.currentIdentity = identity;
    }

    // Uses the account, and makes it the account of the scenario
    useDefaultAccount(account: AccountIdentity) {
        this._defaultAccount = account;
        this.useIdentity(account);
    }

    // The current account, or the default one when the current identity is not an account
    get currentAccountName(): string {
        return this.currentIdentity.kind === 'account' ? this.currentIdentity.name : this.defaultAccount.name;
    }

    // Credentials of the current identity
    get credentials(): AwsCredentialIdentity {
        return this.currentIdentity.credentials;
    }

    // Makes the identity the entity of the scenario, the one its steps act as
    addEntity(identity: Identity) {
        this.entities.push(identity);
    }

    // The last identity the scenario set up
    get entity(): Identity {
        const entity = this.entities.at(-1);
        if (!entity) {
            throw new Error('No entity was set up in this scenario');
        }
        return entity;
    }

    /**
     * Get all saved parameters
     * @param {string} key - key to recover
     * @returns {T} - an object with any saved parameters
     */
    public getSaved<T>(key: string): T {
        return this.saved[key] as T;
    }

    /**
     * Get all saved parameters
     * @param {string} key - key to save
     * @param {*} value - value to save
     * @returns {undefined}
     */
    public addToSaved(key: string, value: unknown): void {
        this.saved[key] = value;
    }

    /**
     * Resets the saved data.
     * @returns {undefined}
     */
    public resetSaved() {
        this.saved = {};
    }

    /**
     * Outcome of the last API call made by a step, to be checked by the next steps
     * @returns {ApiResult} - the saved outcome
     */
    public getResult<T = unknown>(): ApiResult<T> {
        return this.result as ApiResult<T>;
    }

    /**
     * Saves the outcome of an API call for the next steps
     * @param {ApiResult} result - the outcome to save
     * @returns {undefined}
     */
    public setResult(result: ApiResult): void {
        this.result = result;
    }

    /**
     * Sends the S3, IAM and STS requests over HTTPS on port 443, or HTTP on port 80
     * @param {boolean} https - whether to use HTTPS
     * @returns {undefined}
     */
    public useHttps(https: boolean): void {
        this.endpointOverride = { https, port: https ? '443' : '80' };
    }

    /**
     * Goes back to the protocol and port of the world parameters
     * @returns {undefined}
     */
    public resetEndpoint(): void {
        this.endpointOverride = null;
    }

    public get https(): boolean {
        return this.endpointOverride?.https ?? this.parameters.ssl !== false;
    }

    private get port(): string {
        return this.endpointOverride?.port ?? String(this.parameters.port);
    }

    /**
     * Cleanup function for the Zenko world
     * @returns {undefined}
     */
    static async teardown() {}

    async metadataSearchResponseCode(userCredentials: AwsCredentialIdentity, bucketName: string) {
        return await this.awsS3Request(
            'GET',
            `/${bucketName}/?search=${encodeURIComponent('key LIKE "file"')}`,
            userCredentials,
        );
    }

    async putObjectVersionResponseCode(userCredentials: AwsCredentialIdentity, bucketName: string, objectKey: string) {
        return await this.awsS3Request('PUT', `/${bucketName}/${objectKey}`, userCredentials, {
            'x-scal-s3-version-id': '',
        });
    }

    async awsS3Request(
        method: Method,
        path: string,
        userCredentials: AwsCredentialIdentity,
        headers: object = {},
        payload: object = {},
    ): Promise<ApiResult> {
        const interceptor = aws4Interceptor({
            options: {
                region: 'us-east-1',
                service: 's3',
            },
            credentials: userCredentials,
        });

        const axiosInstance = axios.create();
        axiosInstance.interceptors.request.use(interceptor);
        const protocol = this.parameters.ssl === false ? 'http://' : 'https://';
        const axiosConfig: AxiosRequestConfig = {
            method,
            url: `${protocol}s3.${this.parameters.subdomain || constants.DEFAULT_SUBDOMAIN}${path}`,
            headers,
            data: payload,
        };
        try {
            const response: AxiosResponse = await axiosInstance(axiosConfig);
            return { data: response.data as unknown };
        } catch (err) {
            if (!axios.isAxiosError(err) || !err.response) {
                throw err;
            }
            // S3 error bodies are XML: <Error><Code>AccessDenied</Code><Message>...</Message></Error>
            const body = String(err.response.data);
            const error: ApiError = new Error(body.match(/<Message>(.*?)<\/Message>/)?.[1] ?? body);
            error.name = body.match(/<Code>(.*?)<\/Code>/)?.[1] ?? `HTTP ${err.response.status}`;
            error.$metadata = { httpStatusCode: err.response.status };
            return { error };
        }
    }

    // Clients of the current identity
    private currentAwsClients(): AwsClients {
        return this.clientsOf(this.currentIdentity);
    }

    // Clients of the identity, on its site. Unlike useIdentity, this leaves the identity
    // of the next steps as it is.
    clientsOf(identity: Identity): AwsClients {
        return this.awsClientsFor(identity.credentials, identity.site);
    }

    // Clients of the given credentials on a site, the primary one by default, with the
    // protocol and port of the scenario's HTTPS switch
    awsClientsFor(credentials: AwsCredentialIdentity, site = Site.PRIMARY): AwsClients {
        const endpoint = {
            subdomain: this.subdomainOf(site),
            https: this.https,
            port: this.port,
        };
        const key = JSON.stringify([credentials.accessKeyId, credentials.sessionToken, endpoint]);
        let clients = Zenko.awsClients.get(key);
        if (!clients) {
            clients = new AwsClients(credentials, endpoint);
            Zenko.awsClients.set(key, clients);
        }
        return clients;
    }

    // Subdomain of the endpoints of a site, the primary one by default
    subdomainOf(site = Site.PRIMARY): string {
        if (site === Site.PRIMARY) {
            return this.parameters.subdomain;
        }
        assert(this.parameters.DRSubdomain, 'The DR site needs the DRSubdomain world parameter');
        return this.parameters.DRSubdomain;
    }

    get s3(): S3Client {
        return this.currentAwsClients().s3;
    }

    get iam(): IAMClient {
        return this.currentAwsClients().iam;
    }

    get sts(): STSClient {
        return this.currentAwsClients().sts;
    }

    get backbeatRoutes(): BackbeatRoutesClient {
        return this.currentAwsClients().backbeatRoutes;
    }

    get bucketQuota(): BucketQuotaClient {
        return this.currentAwsClients().bucketQuota;
    }

    // Vault client of the identity, on its site
    vaultOf(identity: Identity): VaultClient {
        return new VaultClient({
            host: `iam.${this.subdomainOf(identity.site)}`,
            port: Number(this.port),
            https: this.https,
            credentials: identity.credentials,
        });
    }

    // Vault auth API client of the identity
    vaultAuthOf(identity: Identity): VaultClient {
        if (!this.parameters.VaultAuthHost) {
            throw new Error(
                'Vault auth endpoint is not set. Make sure the `VaultAuthHost` world parameter is defined.',
            );
        }
        return new VaultClient(
            {
                host: this.parameters.VaultAuthHost,
                port: this.https ? 443 : 80,
                https: this.https,
                credentials: identity.credentials,
            },
            { iamOnAdminRoutes: true },
        );
    }

    /**
     * @param {Method} method HTTP Method
     * @param {string} path Path to the API endpoint
     * @param {AxiosRequestHeaders} headers Headers to the request
     * @param {object} payload Payload to the request
     * @returns {object} object
     */
    async managementAPIRequest(
        method: Method,
        path: string,
        headers: object = {},
        payload: object | string = {},
        username?: string,
    ): Promise<{ statusCode: number; data: object } | { statusCode: number; err: unknown }> {
        const token = await this.getWebIdentityToken(
            username || this.parameters.KeycloakUsername || 'storage_manager',
            this.parameters.KeycloakPassword || '123',
            this.parameters.KeycloakHost || 'keycloak.zenko.local',
            this.parameters.KeycloakPort || '80',
            `/auth/realms/${this.parameters.KeycloakRealm || 'zenko'}/protocol/openid-connect/token`,
            this.parameters.KeycloakClientId || constants.K_CLIENT,
            this.parameters.KeycloakGrantType || 'password',
        );
        const axiosInstance = axios.create();
        const protocol = this.parameters.ssl === false ? 'http://' : 'https://';
        // eslint-disable-next-line no-param-reassign
        headers = {
            ...headers,
            'X-Authentication-Token': token,
        };
        const axiosConfig: AxiosRequestConfig = {
            method,
            url: `${protocol}management.${this.parameters.subdomain || constants.DEFAULT_SUBDOMAIN}/api/v1${path}`,
            headers,
            data: payload,
        };
        try {
            const response: AxiosResponse = await axiosInstance(axiosConfig);
            this.logger.debug('Management API request', {
                method,
                path,
                headers,
                payload,
                response: response.data,
                statusCode: response.status,
            });
            return { statusCode: response.status, data: response.data as object };
            /* eslint-disable @typescript-eslint/no-explicit-any */
        } catch (err: any) {
            this.logger.debug('Error when making management API request', {
                method,
                path,
                headers,
                payload,
                err: err.response.data,
                status: err.response.status,
            });
            return {
                statusCode: err.response.status,
                err: err.response.data,
            };
            /* eslint-enable @typescript-eslint/no-explicit-any */
        }
    }

    async addWebsiteEndpoint(
        this: Zenko,
        endpoint: string,
    ): Promise<{ statusCode: number; data: object } | { statusCode: number; err: unknown }> {
        return await this.managementAPIRequest(
            'POST',
            `/config/${this.parameters.InstanceID}/website/endpoint`,
            {
                'Content-Type': 'application/json',
            },
            `"${endpoint}"`,
        );
    }

    async deleteLocation(
        this: Zenko,
        locationName: string,
    ): Promise<{ statusCode: number; data: object } | { statusCode: number; err: unknown }> {
        return await this.managementAPIRequest(
            'DELETE',
            `/config/${this.parameters.InstanceID}/location/${locationName}`,
        );
    }

    saveCreatedObject(objectName: string, versionId: string) {
        const createdObjects = this.getSaved<Map<string, string[]>>('createdObjects') || new Map<string, string[]>();
        createdObjects.set(objectName, (createdObjects.get(objectName) || []).concat(versionId));
        this.addToSaved('createdObjects', createdObjects);
        this.addToSaved('lastVersionId', versionId);
    }

    getCreatedObjects() {
        return this.getSaved<Map<string, string[]>>('createdObjects');
    }

    getCreatedObject(objectName: string) {
        return this.getSaved<Map<string, string[]>>('createdObjects')?.get(objectName);
    }

    getLatestObjectVersion(objectName: string) {
        return this.getSaved<Map<string, string[]>>('createdObjects')?.get(objectName)?.slice(-1)[0];
    }
}

setWorldConstructor(Zenko);
