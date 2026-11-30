import { When, Then } from '@cucumber/cucumber';
import { strict as assert } from 'assert';
import Zenko, { accountNameOf } from '../../world/Zenko';
import { failedWith, settle } from 'common/result';
import { runActionAgainstBucket } from 'steps/utils/utils';

When('the user tries to perform {string} on the bucket', async function (this: Zenko, action: string) {
    await runActionAgainstBucket(this, action);
});

When('the user tries to perform vault auth {string}', async function (this: Zenko, action: string) {
    const { entity } = this;
    switch (action) {
        case 'GetAccountInfo':
            this.setResult(await settle(this.vaultAuthOf(entity).getAccountsByName([accountNameOf(entity)])));
            break;
        default:
            throw new Error(`Action ${action} is not supported`);
    }
});

Then('the user should be able to perform successfully the {string} action', function (this: Zenko, action: string) {
    const { error } = this.getResult();
    assert(!error, `${action} failed: ${error}`);
});

Then('the user should not be able to perform the {string} action', function (this: Zenko, action: string) {
    const { error } = this.getResult();
    assert.strictEqual(error?.name, 'AccessDenied', `${action} should be denied, got ${error ?? 'no error'}`);
});

Then('the user should receive {string} error', function (this: Zenko, error: string) {
    assert.strictEqual(failedWith(this.getResult(), error), true);
});
