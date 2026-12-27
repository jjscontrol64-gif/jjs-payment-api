let loading;
function loadSdk() {
  if (!loading) loading = new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = 'https://js.tosspayments.com/v2/standard';
    script.onload = () => resolve(window.TossPayments);
    script.onerror = () => {
      loading = null;
      reject(new CheckoutError('토스 SDK를 불러오지 못했습니다.', 'SDK_LOAD_FAILED'));
    };
    document.head.append(script);
  });
  return loading;
}

class CheckoutError extends Error {
  constructor(message, code) {
    super(message);
    this.code = code;
  }
}

// Codes are fixed identifiers. SDK messages stay out because they may carry request details.
export function safeCode(value) {
  return typeof value === 'string' && /^[A-Z][A-Z0-9_]{1,63}$/.test(value) ? value : null;
}

function errorCode(error) {
  return safeCode(error?.code) || (/^[A-Z][A-Za-z]{1,63}$/.test(error?.name) ? error.name : 'UNKNOWN');
}

// Toss offers card installments from this amount. Below it the real window sends no installment value.
const INSTALLMENT_MINIMUM = 50000;

function selectionProblem(selection, amount) {
  const method = selection?.paymentMethod;
  const card = selection?.paymentInfo?.card;
  if (method?.method !== 'CARD') return 'METHOD_NOT_CARD';
  if (method.card?.easyPay || card?.easyPay) return 'EASY_PAY_SELECTED';
  if (!card) return 'CARD_INFO_MISSING';
  if (card.cardInstallmentPlan == null) return amount < INSTALLMENT_MINIMUM ? null : 'INSTALLMENT_MISSING';
  return card.cardInstallmentPlan === 0 ? null : 'INSTALLMENT_NOT_ZERO';
}

// The SDK reports a failed Toss API call only as UNKNOWN. Name the host and HTTP status, never the URL.
function failedRequest(since) {
  const failed = globalThis.performance?.getEntriesByType?.('resource').filter(entry => entry.startTime >= since
    && entry.name.startsWith('https://api.tosspayments.com/') && !(entry.responseStatus >= 200 && entry.responseStatus < 400)).at(-1);
  if (!failed) return '';
  return failed.responseStatus ? 'API_HTTP_' + failed.responseStatus : 'API_NO_RESPONSE';
}

export async function openWindow(clientKey, order, successUrl, failUrl) {
  const since = globalThis.performance?.now() ?? 0;
  try {
    await requestCard(clientKey, order, successUrl, failUrl);
  } catch (error) {
    // Only messages authored here may reach the page, including on SDK setup failures.
    let code = errorCode(error);
    if (code === 'UNKNOWN') code = [code, failedRequest(since)].filter(Boolean).join('/');
    console.warn('[checkout] payment window stopped, code=' + code);
    const message = error instanceof CheckoutError ? error.message : '결제창 처리에 실패했습니다. 주문 상태를 확인하세요.';
    throw new Error(message + ' (코드: ' + code + ')');
  }
}

async function requestCard(clientKey, order, successUrl, failUrl) {
  const TossPayments = await loadSdk();
  const widgets = TossPayments(clientKey).widgets({customerKey: TossPayments.ANONYMOUS});
  const {orderId, orderName, amount} = order;
  await widgets.setAmount({currency:'KRW', value:amount});
  const modal = await widgets.renderPaymentWindow({orderName});
  try {
    await new Promise((resolve, reject) => {
      let handled = false;
      modal.on('cancel', () => {
        handled = true;
        reject(new CheckoutError('결제창을 닫았습니다.', 'WINDOW_CLOSED'));
      });
      modal.on('paymentRequest', async selection => {
        if (handled) return;
        handled = true;
        const problem = selectionProblem(selection, amount);
        if (problem) {
          reject(new CheckoutError(problem.endsWith('_MISSING')
            ? '토스가 할부 정보를 보내지 않아 일시불인지 확인하지 못했습니다.'
            : '일반 카드 일시불을 선택하세요. 간편결제는 지원하지 않습니다.', problem));
          return;
        }
        try {
          await widgets.requestPayment({orderId, orderName, successUrl, failUrl, windowTarget:'self'});
          resolve();
        } catch (error) {
          reject(new CheckoutError('결제 인증을 진행하지 못했습니다.', errorCode(error)));
        }
      });
    });
  } finally {
    // A cleanup failure must not replace the reason the window stopped.
    try {
      await modal.destroy();
    } catch (error) {
      console.warn('[checkout] payment window cleanup failed, code=' + errorCode(error));
    }
  }
}
