export function pendingNotice(order, mode) {
  const operation = order.operation === 'CANCEL' ? '취소' : '승인';
  const code = order.events.at(-1)?.resultCode;
  const guidance = {
    PG_AUTH: '테스트 키와 서버 인증 설정을 확인하세요.',
    PG_RATE_LIMITED: '조회 요청이 제한되었습니다. 잠시 후 다시 확인하세요.',
    PG_MISMATCH: '주문 정보와 PG 응답이 일치하지 않습니다.',
    NOT_FOUND: 'PG에서 거래를 찾지 못했습니다.',
    CANCEL_PENDING: '원승인만 확인되어 취소 결과를 기다리고 있습니다.'
  }[code];
  if (order.reviewRequired) {
    const ledger = mode === 'toss-test' ? '토스 개발자센터의 테스트 결제내역' : '모의 PG 원장';
    return [operation + ' 확인 보류.', guidance,
      '같은 거래를 다시 요청하지 마세요. 주문번호와 금액을 ' + ledger + '과 대조하세요.']
      .filter(Boolean).join(' ');
  }
  return guidance || operation + ' 결과가 확정되지 않았습니다. 잠시 후 PG 결과를 다시 확인하세요.';
}
