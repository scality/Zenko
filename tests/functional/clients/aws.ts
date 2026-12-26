import { S3Client } from '@aws-sdk/client-s3';
import { IAMClient } from '@aws-sdk/client-iam';
import { STSClient } from '@aws-sdk/client-sts';
import { BackbeatRoutesClient, BucketQuotaClient } from '@scality/cloudserverclient';
import { AwsCredentialIdentity, MiddlewareStack } from '@aws-sdk/types';

export interface AwsEndpoint {
    subdomain: string;
    https: boolean;
    port: string;
}

function reportHttpStatus<Input extends object, Output extends object>(stack: MiddlewareStack<Input, Output>) {
    stack.add(
        next => async args => {
            try {
                return await next(args);
            } catch (error) {
                const status = (error as { $metadata?: { httpStatusCode?: number } }).$metadata?.httpStatusCode;
                if (error instanceof Error && status) {
                    const { stack } = error;
                    const header = `${error.name}: ${error.message}`;
                    error.message += ` (HTTP ${status})`;
                    error.stack = stack?.replace(header, `${error.name}: ${error.message}`);
                }
                throw error;
            }
        },
        { step: 'initialize', name: 'reportHttpStatus' },
    );
}

export interface AwsClients {
    s3Client: S3Client;
    iamClient: IAMClient;
    stsClient: STSClient;
    backbeatRoutesClient: BackbeatRoutesClient;
    bucketQuotaClient: BucketQuotaClient;
}

/**
 * S3, IAM, STS, backbeat routes and bucket quota clients for one set of credentials, on <service>.<subdomain>.
 */
export function awsClients(credentials: AwsCredentialIdentity, { subdomain, https, port }: AwsEndpoint): AwsClients {
    const endpoint = (service: string) => `${https ? 'https' : 'http'}://${service}.${subdomain}:${port}`;
    // No SDK retries: some tests assert on throttling and transient errors themselves
    const config = { region: 'us-east-1', credentials, maxAttempts: 1 };
    const clients = {
        s3Client: new S3Client({ ...config, endpoint: endpoint('s3'), forcePathStyle: true }),
        iamClient: new IAMClient({ ...config, endpoint: endpoint('iam') }),
        stsClient: new STSClient({ ...config, endpoint: endpoint('sts') }),
        backbeatRoutesClient: new BackbeatRoutesClient({ ...config, endpoint: endpoint('s3') }),
        bucketQuotaClient: new BucketQuotaClient({ ...config, endpoint: endpoint('s3') }),
    };
    reportHttpStatus(clients.s3Client.middlewareStack);
    reportHttpStatus(clients.iamClient.middlewareStack);
    reportHttpStatus(clients.stsClient.middlewareStack);
    reportHttpStatus(clients.backbeatRoutesClient.middlewareStack);
    reportHttpStatus(clients.bucketQuotaClient.middlewareStack);
    return clients;
}
