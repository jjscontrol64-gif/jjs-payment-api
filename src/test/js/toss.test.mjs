import {test} from 'node:test';
import assert from 'node:assert/strict';
import {openWindow} from '../../main/resources/static/toss.js';

// No network or credentials. Model the SDK methods called by our event handlers.
const order = {orderId:'ORDER_12345', orderName:'테스트 주문', amount:10000};
const selected = {paymentMethod:{method:'CARD'}, paymentInfo:{card:{cardInstallmentPlan:0}}};
globalThis.document = {createElement: () => ({}), head:{append: script => script.onload()}};
let currentWidgets;
const sdk = () => ({widgets: ({customerKey}) => {
  assert.equal(customerKey, 'ANONYMOUS');
  return currentWidgets;
}});
sdk.ANONYMOUS = 'ANONYMOUS';
globalThis.window = {TossPayments:sdk};

function setup(events) {
  const listeners = {};
  const calls = [];
  const modal = {
    on(name, listener) {
      listeners[name] = listener;
      if (name === 'paymentRequest') queueMicrotask(() => {
        for (const [event, payload] of events) listeners[event](payload);
      });
    },
    destroy() { calls.push('destroy'); }
  };
  currentWidgets = {
    setAmount(amount) { calls.push(amount); },
    renderPaymentWindow(options) { calls.push(options); return modal; },
    requestPayment(options) { calls.push(options); }
  };
  return {calls, pending:openWindow('fixture', order, '/success', '/fail')};
}

test('duplicate card events submit the order and redirect URLs only once', async () => {
  const {calls, pending} = setup([['paymentRequest', selected], ['paymentRequest', selected]]);
  await pending;
  assert.deepEqual(calls, [
    {currency:'KRW', value:10000}, {orderName:'테스트 주문'},
    {orderId:'ORDER_12345', orderName:'테스트 주문', successUrl:'/success', failUrl:'/fail', windowTarget:'self'},
    'destroy'
  ]);
});

test('cancel followed by a queued payment event cannot submit', async () => {
  const {calls, pending} = setup([['cancel'], ['paymentRequest', selected]]);
  await assert.rejects(pending, /닫았습니다/);
  assert.deepEqual(calls, [{currency:'KRW', value:10000}, {orderName:'테스트 주문'}, 'destroy']);
});

test('reject installments, missing selection evidence and non-card methods', async () => {
  for (const choice of [
    {...selected, paymentInfo:{card:{cardInstallmentPlan:3}}},
    {...selected, paymentInfo:{}},
    {...selected, paymentMethod:{method:'TRANSFER'}}
  ]) {
    const {pending, calls} = setup([['paymentRequest', choice]]);
    await assert.rejects(pending, /일시불/);
    assert.deepEqual(calls, [{currency:'KRW', value:10000}, {orderName:'테스트 주문'}, 'destroy']);
  }
});

test('a CARD route with an easy payment provider cannot start card authentication', async () => {
  for (const choice of [
    {...selected, paymentMethod:{method:'CARD', card:{easyPay:'TOSSPAY'}}},
    {...selected, paymentInfo:{card:{cardInstallmentPlan:0, easyPay:'TOSSPAY'}}}
  ]) {
    const {pending, calls} = setup([['paymentRequest', choice]]);
    await assert.rejects(pending, /일시불/);
    assert.equal(calls.some(call => call.orderId), false);
  }
});

test('provider setup errors cannot leak raw details to checkout', async () => {
  const {pending} = setup([]);
  currentWidgets.renderPaymentWindow = () => { throw new Error('private provider detail'); };
  await assert.rejects(pending, error => !error.message.includes('private provider detail'));
});
