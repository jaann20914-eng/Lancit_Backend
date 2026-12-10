# 계약 최종 승인 동시 요청 — 확인과 변경을 조건부 UPDATE 하나로

## 문제
`approveContract`는 상태를 SELECT로 확인(`NEGOTIATING_C`인지)한 뒤 PDF를 만들고 마지막에 조건 없는 `UPDATE ... SET status`를 실행했다.
두 요청이 동시에 들어오면 둘 다 확인을 통과해 **계약서 PDF가 요청 수만큼 생성**될 수 있었다. 수락·발송·완료·취소·스케줄러 전이도 같은 구조였다.

## 원인
check-then-act. 확인(SELECT)과 변경(UPDATE)이 서로 다른 문장이라 그 사이에 다른 트랜잭션이 끼어들 수 있다.

## 해결
- `ContractMapper.transitionStatus(id, from, to)` — `UPDATE contract SET status = #{to} WHERE contract_id = #{id} AND status = #{from}`
- 영향 행이 1이 아니면 `CONTRACT_ALREADY_PROCESSED`(409). InnoDB 행 잠금이 두 번째 UPDATE를 첫 커밋 뒤로 미루고, 그때는 상태가 바뀌어 0행.
- **상태를 먼저 선점한 뒤** PDF 생성·문서 INSERT 같은 부수효과를 실행. 부수효과가 실패하면 트랜잭션 롤백으로 상태도 되돌아간다.
- 스케줄러(IN_PROGRESS → COMPLETED_PENDING)도 같은 메서드로, 0행이면 건너뜀.

## 검증
- `ContractServiceTest`: 패자 요청은 PDF 생성 전 차단 / 상태 선점이 PDF·INSERT보다 먼저 / 취소-승인 경합
- `performance/ContractApproveConcurrencyTest` (실제 MySQL, 동시 2·10·50건): 개선 전 PDF = 요청 수, 개선 후 PDF = 1
