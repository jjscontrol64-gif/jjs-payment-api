import {pendingNotice} from './recovery.js';

const el = id => document.getElementById(id);
const query = new URLSearchParams(location.search);
const validId = id => /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(id);
let id = validId(query.get('id')) ? query.get('id') : null;
const link = () => id ? '/?id=' + id : '/';
const path = () => '/api/payments/' + id;
const callback = query.has('result');
history.replaceState(null, '', link());

let config, order, busy = false;
const labels = {
  READY: '결제 대기', CONFIRMING: '승인 중', PAID: '결제 완료',
  FAILED: '승인 거절', CANCELING: '취소 중', CANCELED: '취소 완료'
};
const actions = { CREATE: '주문 생성', CONFIRM: '승인', CANCEL: '취소', RECONCILE: 'PG 재조회' };
const statusText = (status, operation) => status === 'UNKNOWN'
  ? (operation === 'CANCEL' ? '취소 확인 중' : '승인 확인 중') : labels[status];
const pending = () => ['UNKNOWN', 'CONFIRMING', 'CANCELING'].includes(order?.status);
const recentKey = () => 'jjs.last.' + config.mode;
const nonceKey = () => 'jjs.callback.' + config.mode + '.' + id;

async function api(url, method = 'GET', body) {
  const response = await fetch(url, {
    method, cache: 'no-store', credentials: 'omit', redirect: 'error',
    headers: body ? {'Content-Type': 'application/json'} : {},
    body: body && JSON.stringify(body)
  });
  if (!response.ok) {
    const message = {400: '입력값과 금액을 확인하세요.', 404: '이 환경에서 주문을 찾을 수 없습니다.',
      409: '이미 처리된 주문인지 확인하세요.', 503: '저장 결과를 확인하지 못했습니다.'};
    throw new Error(message[response.status] || '서버 응답을 확인할 수 없습니다.');
  }
  return response.json();
}

function render() {
  const button = el('action');
  const paid = order?.status === 'PAID';
  const missing = id && !order;
  el('new').hidden = !id;
  el('new').disabled = busy || !config;
  el('refresh').disabled = busy || !id || !config;
  el('recent').hidden = !!id || busy || !el('recent').hasAttribute('href');
  button.hidden = !!order && ['FAILED', 'CANCELED'].includes(order.status);
  button.disabled = busy || !config;
  button.className = paid ? 'danger' : 'primary';
  button.textContent = busy ? '처리 중…' : missing ? '주문 다시 불러오기' : !order ? '테스트 주문 만들기'
    : paid ? '전액 취소하기' : pending() ? 'PG 결과 다시 확인' : '10,000원 결제하기';
  if (!order) return;
  el('status').dataset.state = order.status;
  el('status').textContent = statusText(order.status, order.operation);
  el('number').textContent = order.orderId;
  el('name').textContent = order.orderName;
  el('amount').firstChild.nodeValue = order.amount.toLocaleString('ko-KR');
  el('empty').hidden = true;
  el('count').textContent = order.events.length;
  let operation;
  const items = order.events.map(event => {
    if (event.operation !== 'RECONCILE') operation = event.operation;
    const item = document.createElement('li');
    const line = document.createElement('div');
    const title = document.createElement('b');
    const time = document.createElement('time');
    const detail = document.createElement('small');
    title.textContent = actions[event.operation] + ' · ' + statusText(event.nextStatus, operation);
    time.dateTime = event.createdAt;
    time.textContent = new Date(event.createdAt).toLocaleTimeString('ko-KR', {hour12:false});
    detail.textContent = (event.previousStatus || '—') + ' → ' + event.nextStatus + ' · ' + event.resultCode;
    line.append(title, time);
    item.append(line, detail);
    return item;
  });
  el('events').replaceChildren(...items);
  el('events').scrollTop = el('events').scrollHeight;
}

async function read() {
  order = await api(path());
  try { localStorage.setItem(recentKey(), id); } catch { /* The URL also restores this order. */ }
  const code = order.events.at(-1).resultCode;
  el('notice').textContent = pending() ? pendingNotice(order, config.mode)
    : code === 'CANCEL_REJECTED' ? '취소가 거절되어 원래 결제가 유지됩니다.'
    : order.status === 'FAILED' ? '승인이 거절되었습니다. 새 주문을 만들어 주세요.' : '';
}

function showError(message) {
  el('notice').dataset.error = '';
  el('notice').textContent = message;
}

function showEnvironment() {
  const started = new Date(config.startedAt).toLocaleString('ko-KR', {hour12: false});
  el('mode').textContent = config.mode === 'mock' ? '모의 결제' : '토스 테스트';
  el('environment').textContent = 'DB ' + config.database + ' · 서버 시작 ' + started;
}

// A failed write may already have reached the server. Refresh only, never repeat the POST.
async function run(task) {
  if (busy) return;
  busy = true;
  if ('error' in el('notice').dataset) el('notice').textContent = '';
  delete el('notice').dataset.error;
  render();
  try {
    await task();
  } catch (error) {
    if (id && config) {
      try { await read(); } catch { order = null; }
    }
    showError(error.constructor === Error ? error.message : '처리 결과를 확인할 수 없습니다. 새로고침해 주세요.');
  } finally {
    busy = false;
    render();
  }
}

async function create() {
  const created = await api('/api/payments', 'POST');
  id = created.id;
  order = null;
  history.replaceState(null, '', link());
  await read();
}

async function write(suffix, body) {
  await api(path() + suffix, 'POST', body);
  await read();
}

function promptDialog(dialog) {
  return new Promise(resolve => {
    dialog.returnValue = '';
    dialog.addEventListener('close', () => resolve(dialog.returnValue), {once:true});
    dialog.showModal();
  });
}

async function cancel() {
  const input = el('reason');
  input.maxLength = config.reasonLimit;
  el('reason-label').textContent = '취소 사유 (최대 ' + input.maxLength + '자)';
  input.value = '';
  if (await promptDialog(el('cancel')) !== 'cancel') return;
  const cancelReason = input.value.trim();
  if (!cancelReason) throw new Error('취소 사유를 입력하세요.');
  await write('/cancel', {cancelReason});
}

async function pay() {
  const nonce = crypto.randomUUID();
  sessionStorage.setItem(nonceKey(), nonce);
  const back = result => location.origin + link() + '&result=' + result + '&state=' + nonce;
  if (config.mode === 'mock') {
    const result = await promptDialog(el('auth'));
    const url = new URL(back(result === 'success' ? 'success' : 'fail'));
    if (result === 'success') {
      url.searchParams.set('orderId', order.orderId);
      url.searchParams.set('amount', order.amount);
      url.searchParams.set('paymentKey', crypto.randomUUID());
    }
    location.replace(url);
    return;
  }
  const {openWindow} = await import('./toss.js');
  await openWindow(config.clientKey, order, back('success'), back('fail'));
  // A redirect replaces this page while the request is still pending, so returning here means it never started.
  throw new Error('카드 인증 화면으로 이동하지 않고 결제창이 닫혔습니다. (코드: NO_REDIRECT)');
}

async function handleReturn() {
  const state = sessionStorage.getItem(nonceKey());
  if (!state || query.get('state') !== state) throw new Error('인증 요청이 일치하지 않습니다. 주문 상태를 확인하세요.');
  sessionStorage.removeItem(nonceKey());
  if (query.get('result') !== 'success') {
    const {safeCode} = await import('./toss.js');
    const code = safeCode(query.get('code'));
    showError('카드 인증이 취소되었거나 실패했습니다. 주문 상태를 확인하세요.' + (code ? ' (코드: ' + code + ')' : ''));
    return;
  }
  const paymentKey = query.get('paymentKey');
  if (order.status !== 'READY') return;
  if (query.get('orderId') !== order.orderId || query.get('amount') !== String(order.amount) || !paymentKey) {
    throw new Error('주문 정보가 일치하지 않아 승인을 중단했습니다.');
  }
  await api('/api/payments/confirm', 'POST', {orderId: order.orderId, amount: order.amount, paymentKey});
  await read();
}

el('new').onclick = () => run(create);
el('refresh').onclick = () => run(read);
el('action').onclick = () => run(!id ? create : !order ? read : pending() ? () => write('/reconcile')
  : order.status === 'PAID' ? cancel : pay);
window.addEventListener('pageshow', event => { if (event.persisted) location.reload(); });

run(async () => {
  config = await api('/api/checkout');
  showEnvironment();
  if (id) {
    await read();
    if (callback) await handleReturn();
  } else {
    try {
      const recent = localStorage.getItem(recentKey());
      if (validId(recent)) el('recent').href = '/?id=' + recent;
    } catch { /* Storage is optional. */ }
  }
}).finally(() => { for (const name of [...query.keys()]) query.delete(name); });
