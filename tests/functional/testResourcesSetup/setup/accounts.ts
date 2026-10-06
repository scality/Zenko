import { STSClient, AssumeRoleWithWebIdentityCommand } from '@aws-sdk/client-sts';
import { PensieveClient } from 'clients/pensieveClient';
import { KubernetesClient } from 'clients/k8s';
import { AwsCredentialIdentity } from '@aws-sdk/types';
import { Env } from '../config';

export async function createAccounts(
    pensieveClient: PensieveClient,
    stsClient: STSClient,
    k8sClient: KubernetesClient,
    env: Env,
    accountNames: string[],
): Promise<Record<string, AwsCredentialIdentity>> {
    const creds: Record<string, AwsCredentialIdentity> = {};
    for (const accountName of accountNames) {
        const user = await pensieveClient.createUser(env.UUID, accountName);
        const { Credentials } = await stsClient.send(
            new AssumeRoleWithWebIdentityCommand({
                RoleArn: `arn:aws:iam::${user.id}:role/scality-internal/storage-manager-role`,
                RoleSessionName: 'end2end',
                WebIdentityToken: env.TOKEN,
                DurationSeconds: 60 * 60 * 12, // 12 hours, max allows by sts assume role
            }),
        );
        const { AccessKeyId, SecretAccessKey, SessionToken } = Credentials ?? {};
        if (!AccessKeyId || !SecretAccessKey || !SessionToken) {
            throw new Error(`Incomplete credentials returned from STS for account ${accountName}`);
        }
        // setup-e2e-env.sh reads these PascalCase keys from the secret
        await k8sClient.createSecretIfMissing(env.NAMESPACE, `end2end-account-${user.userName}`, {
            AccessKeyId,
            SecretAccessKey,
            SessionToken,
            AccountId: user.id,
        });
        console.log(`Created account: ${accountName}`);
        creds[accountName] = { accessKeyId: AccessKeyId, secretAccessKey: SecretAccessKey, sessionToken: SessionToken };
    }
    return creds;
}
