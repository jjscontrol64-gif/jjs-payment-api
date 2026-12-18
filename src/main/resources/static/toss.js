let loading;
function loadSdk() {
  if (!loading) loading = new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = 'https://js.tosspayments.com/v2/standard';
    script.onload = () => resolve(window.TossPayments);
    script.onerror = () => {
      loading = null;
      reject(new Error('토스 SDK를 불러오지 못했습니다.'));
    };
    document.head.append(script);
  });
  return loading;
}

export async function openWindow(clientKey, order, successUrl, failUrl) {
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
        reject(new Error('결제창을 닫았습니다.'));
      });
      modal.on('paymentRequest', async selection => {
        if (handled) return;
        handled = true;
        if (selection?.paymentMethod?.method !== 'CARD' || selection.paymentInfo?.card?.cardInstallmentPlan !== 0) {
          reject(new Error('카드 일시불을 선택하세요.'));
          return;
        }
        try {
          await widgets.requestPayment({orderId, orderName, successUrl, failUrl, windowTarget:'self'});
          resolve();
        } catch {
          reject(new Error('결제 인증을 진행하지 못했습니다.'));
        }
      });
    });
  } finally {
    await modal.destroy();
  }
}
