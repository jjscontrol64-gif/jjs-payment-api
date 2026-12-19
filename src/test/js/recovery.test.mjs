import {test} from 'node:test';
import assert from 'node:assert/strict';
import {pendingNotice} from '../../main/resources/static/recovery.js';

const lost = {operation:'CONFIRM', reviewRequired:false, events:[{resultCode:'RESPONSE_LOST'}]};

test('a recent unknown suggests lookup without asking for another payment', () => {
  const message = pendingNotice(lost, 'mock');
  assert.match(message, /승인/);
  assert.match(message, /다시 확인/);
  assert.doesNotMatch(message, /확인 보류/);
});

test('a stale cancellation directs the operator to the right ledger', () => {
  const order = {...lost, operation:'CANCEL', reviewRequired:true};
  const message = pendingNotice(order, 'toss-test');
  assert.match(message, /취소 확인 보류/);
  assert.match(message, /개발자센터/);
  assert.match(message, /다시 요청하지/);
  assert.match(pendingNotice(order, 'mock'), /모의 PG/);
});

test('manual review does not hide a rate limit or expose a raw provider error', () => {
  const order = {...lost, reviewRequired:true, events:[{resultCode:'PG_RATE_LIMITED', message:'private error'}]};
  const message = pendingNotice(order, 'toss-test');
  assert.match(message, /승인 확인 보류/);
  assert.match(message, /잠시 후/);
  assert.doesNotMatch(message, /private error/);
});
