import {test} from 'node:test';
import assert from 'node:assert/strict';
import {openWindow, safeCode} from '../../main/resources/static/toss.js';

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
const warnings = [];
console.warn = line => warnings.push(line);

function setup(events, amount = order.amount) {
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
  return {calls, pending:openWindow('fixture', {...order, amount}, '/success', '/fail')};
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
    await assert.rejects(pending, /일시불.*(INSTALLMENT_NOT_ZERO|CARD_INFO_MISSING|METHOD_NOT_CARD)/);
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

test('the SDK error code is shown and logged without its message', async () => {
  warnings.length = 0;
  const {pending, calls} = setup([['paymentRequest', selected]]);
  currentWidgets.requestPayment = async () => {
    throw Object.assign(new Error('private provider detail'), {code:'NEED_AGREEMENT_WITH_REQUIRED_TERMS'});
  };
  await assert.rejects(pending, error => error.message.includes('NEED_AGREEMENT_WITH_REQUIRED_TERMS')
    && !error.message.includes('private provider detail'));
  assert.deepEqual(warnings, ['[checkout] payment window stopped, code=NEED_AGREEMENT_WITH_REQUIRED_TERMS']);
  assert.equal(calls.at(-1), 'destroy');
});

const withPlan = plan => [['paymentRequest', {...selected, paymentInfo:{card:{cardInstallmentPlan:plan}}}]];

test('an omitted installment value proceeds where Toss offers no installments', async () => {
  for (const plan of [undefined, null]) {
    const {pending, calls} = setup(withPlan(plan), 49999);
    await pending;
    assert.equal(calls.filter(call => call.orderId).length, 1);
  }
});

test('a chosen or unverifiable installment cannot start authentication', async () => {
  for (const [plan, code, amount] of [[undefined, 'INSTALLMENT_MISSING', 50000], [null, 'INSTALLMENT_MISSING', 50000],
    [3, 'INSTALLMENT_NOT_ZERO', 10000], ['0', 'INSTALLMENT_NOT_ZERO', 10000]]) {
    const {pending, calls} = setup(withPlan(plan), amount);
    await assert.rejects(pending, error => error.message.includes(code));
    assert.equal(calls.some(call => call.orderId), false);
  }
});

test('a cleanup failure cannot hide why the window stopped', async () => {
  const {pending} = setup([['paymentRequest', selected]]);
  const render = currentWidgets.renderPaymentWindow;
  currentWidgets.renderPaymentWindow = options => Object.assign(render(options), {
    destroy() { throw new Error('private cleanup detail'); }
  });
  currentWidgets.requestPayment = async () => { throw Object.assign(new Error('x'), {code:'INVALID_PARAMETERS'}); };
  await assert.rejects(pending, /INVALID_PARAMETERS/);
});

test('an unknown SDK error names a failed Toss API request without its URL', async () => {
  const original = performance.getEntriesByType;
  try {
    for (const [status, code] of [[0, 'UNKNOWN/API_NO_RESPONSE'], [401, 'UNKNOWN/API_HTTP_401'], [200, 'UNKNOWN']]) {
      performance.getEntriesByType = () => [
        {name:'https://api.tosspayments.com/v1/private-path', startTime:Infinity, responseStatus:status}];
      const {pending} = setup([]);
      currentWidgets.renderPaymentWindow = () => { throw Object.assign(new Error('x'), {code:'UNKNOWN'}); };
      await assert.rejects(pending, error => error.message.includes('(코드: ' + code + ')') && !error.message.includes('private'));
    }
  } finally {
    performance.getEntriesByType = original;
  }
});

test('only fixed identifiers count as codes', () => {
  assert.equal(safeCode('PAY_PROCESS_CANCELED'), 'PAY_PROCESS_CANCELED');
  for (const value of [null, undefined, 42, '', 'test_gck_abc', '<img src=x>', 'A B', 'A'.repeat(65)]) {
    assert.equal(safeCode(value), null);
  }
});
