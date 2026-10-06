import { S3Client } from '@aws-sdk/client-s3';
import { IAMClient } from '@aws-sdk/client-iam';
import { STSClient } from '@aws-sdk/client-sts';
import { BackbeatRoutesClient } from '@scality/cloudserverclient';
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

/**
 * S3, IAM, STS and backbeat routes clients for one set of credentials, on <service>.<subdomain>.
 */
export class AwsClients {
    readonly s3: S3Client;
    readonly iam: IAMClient;
    readonly sts: STSClient;
    readonly backbeatRoutes: BackbeatRoutesClient;

    constructor(credentials: AwsCredentialIdentity | undefined, { subdomain, https, port }: AwsEndpoint) {
        const endpoint = (service: string) => `${https ? 'https' : 'http'}://${service}.${subdomain}:${port}`;
        // No SDK retries: some tests assert on throttling and transient errors themselves
        const config = { region: 'us-east-1', credentials, maxAttempts: 1 };
        this.s3 = new S3Client({ ...config, endpoint: endpoint('s3'), forcePathStyle: true });
        this.iam = new IAMClient({ ...config, endpoint: endpoint('iam') });
        this.sts = new STSClient({ ...config, endpoint: endpoint('sts') });
        this.backbeatRoutes = new BackbeatRoutesClient({ ...config, endpoint: endpoint('s3') });
        reportHttpStatus(this.s3.middlewareStack);
        reportHttpStatus(this.iam.middlewareStack);
        reportHttpStatus(this.sts.middlewareStack);
        reportHttpStatus(this.backbeatRoutes.middlewareStack);
    }
}
