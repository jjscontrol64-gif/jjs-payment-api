let loading;
function loadSdk() {
  if (!loading) loading = new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = 'https://js.tosspayments.com/v2/standard';
    script.onload = () => resolve(window.TossPayments);
    script.onerror = () => {
      loading = null;
      reject(new CheckoutError('토스 SDK를 불러오지 못했습니다.'));
    };
    document.head.append(script);
  });
  return loading;
}

class CheckoutError extends Error {}

export async function openWindow(clientKey, order, successUrl, failUrl) {
  try {
    await requestCard(clientKey, order, successUrl, failUrl);
  } catch (error) {
    // Only messages authored here may reach the page, including on SDK setup/cleanup failures.
    throw new Error(error instanceof CheckoutError ? error.message : '결제창 처리에 실패했습니다. 주문 상태를 확인하세요.');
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
        reject(new CheckoutError('결제창을 닫았습니다.'));
      });
      modal.on('paymentRequest', async selection => {
        if (handled) return;
        handled = true;
        const card = selection?.paymentInfo?.card;
        if (selection?.paymentMethod?.method !== 'CARD' || selection.paymentMethod.card?.easyPay
            || card?.easyPay || card?.cardInstallmentPlan !== 0) {
          reject(new CheckoutError('일반 카드 일시불을 선택하세요. 간편결제는 지원하지 않습니다.'));
          return;
        }
        try {
          await widgets.requestPayment({orderId, orderName, successUrl, failUrl, windowTarget:'self'});
          resolve();
        } catch {
          reject(new CheckoutError('결제 인증을 진행하지 못했습니다.'));
        }
      });
    });
  } finally {
    await modal.destroy();
  }
}
