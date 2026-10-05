import VaultIAMClient from 'vaultclient/lib/IAMClient';
import { AwsCredentialIdentity } from '@aws-sdk/types';

export interface VaultConnection {
    host: string;
    port: number;
    https: boolean;
    credentials: AwsCredentialIdentity;
}

export interface VaultAccount {
    id: string;
    name: string;
    arn: string;
}

export interface RolesForWebIdentity {
    data: {
        IsTruncated: boolean;
        Accounts: {
            Name: string;
            CreationDate: string;
            Roles: {
                Name: string;
                Arn: string;
            }[];
        }[];
        Marker?: string;
    };
}

// vaultclient only takes callbacks
function call<T>(fn: (callback: (err: unknown, data: T) => void) => void): Promise<T> {
    return new Promise<T>((resolve, reject) => fn((err, data) => (err ? reject(err) : resolve(data))));
}

/**
 * Client of the Vault API, signed with one set of credentials.
 */
export class VaultClient {
    private readonly client: VaultIAMClient;

    /**
     * @param iamOnAdminRoutes - sign the admin routes with the IAM credentials of a
     * regular user, as the Vault auth API expects
     */
    constructor({ host, port, https, credentials }: VaultConnection, { iamOnAdminRoutes = false } = {}) {
        this.client = new VaultIAMClient(
            host,
            port,
            https,
            undefined,
            undefined,
            undefined,
            true,
            credentials.accessKeyId,
            credentials.secretAccessKey,
            undefined,
            undefined,
            credentials.sessionToken,
        );
        if (iamOnAdminRoutes) {
            this.client.enableIAMOnAdminRoutes();
        }
    }

    // Account management, with admin credentials

    async createAccount(accountName: string): Promise<{ account: VaultAccount }> {
        const options = { email: `${accountName}@scality.com`, quota: '' };
        return call(cb => this.client.createAccount(accountName, options, cb));
    }

    async getAccount(accountName: string): Promise<VaultAccount> {
        return call(cb => this.client.getAccount({ accountName }, cb));
    }

    async deleteAccount(accountName: string): Promise<void> {
        await call(cb => this.client.deleteAccount(accountName, cb));
    }

    async generateAccountAccessKey(accountName: string): Promise<AwsCredentialIdentity> {
        const key = await call<{ id: string; value: string }>(cb =>
            this.client.generateAccountAccessKey(accountName, cb, {}),
        );
        return { accessKeyId: key.id, secretAccessKey: key.value };
    }

    async getRolesForWebIdentity(webIdentityToken: string, marker?: string): Promise<RolesForWebIdentity> {
        return call(cb => this.client.getRolesForWebIdentity(webIdentityToken, { maxItems: 1000, marker }, cb));
    }

    // Auth API, with a regular user's credentials and iamOnAdminRoutes

    async getAccountsByName(accountNames: string[]): Promise<unknown> {
        return call(cb => this.client.getAccounts(accountNames, undefined, undefined, { accountNames: true }, cb));
    }
}
