/**
 * Error of an API call. AWS SDK service exceptions also carry the HTTP status
 * and whether the request was throttled.
 */
export type ApiError = Error & {
    $metadata?: { httpStatusCode?: number };
    $retryable?: { throttling?: boolean };
};

/**
 * Outcome of an API call, kept on the World between the step that makes the
 * call and the steps that check it.
 */
export interface ApiResult<T = unknown> {
    data?: T;
    error?: ApiError;
}

/**
 * Waits for a request and keeps either its response or its error, for steps
 * whose outcome is checked later rather than thrown.
 */
export async function settle<T>(request: Promise<T>): Promise<ApiResult<T>> {
    try {
        return { data: await request };
    } catch (error) {
        return { error: error as ApiError };
    }
}

/**
 * Whether the call failed with the error a scenario names: its exact name, like
 * "AccessDenied", or a part of its message, like "Bucket is missing Object Lock
 * Configuration". Code that knows the error compares its name instead.
 */
export function failedWith(result: ApiResult, expected: string): boolean {
    return !!result.error && (result.error.name === expected || result.error.message.includes(expected));
}
