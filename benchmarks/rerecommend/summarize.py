"""Summarize measured samples without hiding unsuccessful or incomplete requests."""
import csv
import json
import math
import sys
from collections import defaultdict
from pathlib import Path


def percentile(values, fraction):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(len(ordered) * fraction) - 1)]


def summarize(rows):
    groups = defaultdict(list)
    for row in rows:
        if row['warmup'] == 'false':
            groups[(row['mode'], row['round'])].append(row)
    result = []
    for (mode, round_number), samples in sorted(groups.items()):
        valid = [r for r in samples if r['http_status'] == '204' and not r['error']
                 and float(r['completion_ms']) >= 0 and int(r['candidates']) == 10]
        entry = dict(mode=mode, round=int(round_number), requests=len(samples), valid=len(valid),
                     http_failed=sum(r['http_status'] != '204' for r in samples),
                     incomplete=sum(float(r['completion_ms']) < 0 for r in samples),
                     invalid=sum(bool(r['error']) for r in samples))
        for metric in ['response', 'completion', 'handoff', 'ai', 'dispatch_lag']:
            values = [float(r[metric + '_ms']) for r in valid]
            for label, fraction in [('p50', .5), ('p95', .95), ('max', 1)]:
                entry[metric + '_' + label + '_ms'] = percentile(values, fraction)
        result.append(entry)
    return result


def main(directory):
    path = Path(directory)
    environment = (path / 'environment.txt').read_text()
    smoke = 'smoke=true' in environment
    with (path / 'samples.csv').open(newline='') as source:
        rows = list(csv.DictReader(source))
    results = summarize(rows)
    pooled = summarize([dict(row, round='0') for row in rows])
    (path / 'summary.json').write_text(json.dumps(results, indent=2) + '\n')
    (path / 'pooled-summary.json').write_text(json.dumps(pooled, indent=2) + '\n')
    lines = ['# 재추천 동기·비동기 응답시간 비교' + (' — 소규모 기동·정합성 검증' if smoke else ''), '',
             '실행 상태: ' + ('전체 실행 및 결과 검증 완료' if (path / 'SUCCESS').exists() else '미완료 — 성공 수치로 인용 금지'), '',
             '단위 ms. p50/p95는 성공 및 결과 검증을 통과한 요청의 nearest-rank 백분위수. 워밍업 제외.', '',
             '| 방식 | 반복 | 요청/유효 | HTTP 실패 | 미완료 | 응답 p50 | 응답 p95 | 결과 완료 p50 | 결과 완료 p95 | 전달 대기 p95 |',
             '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |']
    def fmt(value):
        return 'N/A' if value is None else '{:.2f}'.format(value)
    for r in results:
        lines.append('| {} | {} | {}/{} | {} | {} | {} | {} | {} | {} | {} |'.format(
            r['mode'], r['round'], r['requests'], r['valid'], r['http_failed'], r['incomplete'],
            fmt(r['response_p50_ms']), fmt(r['response_p95_ms']), fmt(r['completion_p50_ms']),
            fmt(r['completion_p95_ms']), fmt(r['handoff_p95_ms'])))
    lines += ['', '## 전체 측정 표본', '',
              '반복별 p95를 평균내지 않고 워밍업을 제외한 원시 표본을 합쳐 다시 계산했다.', '',
              '| 방식 | 요청/유효 | 응답 p50 | 응답 p95 | 결과 완료 p50 | 결과 완료 p95 | 전송 지연 p95 / 최대 |',
              '| --- | ---: | ---: | ---: | ---: | ---: | ---: |']
    for r in pooled:
        lines.append('| {} | {}/{} | {} | {} | {} | {} | {} / {} |'.format(
            r['mode'], r['requests'], r['valid'], fmt(r['response_p50_ms']), fmt(r['response_p95_ms']),
            fmt(r['completion_p50_ms']), fmt(r['completion_p95_ms']),
            fmt(r['dispatch_lag_p95_ms']), fmt(r['dispatch_lag_max_ms'])))
    lines += ['', '## 조건', '',
              '- 외부 지연 3초, 2 req/s, 모드별 워밍업 10건 뒤 100건 × 3회. 본 측정 600건, 워밍업 60건.',
              '- 추천 Consumer 8개, prefetch 1, DB pool 32. 독립 회원·그룹·세션별 요청, 메뉴 20개 중 10개 저장.',
              '- 반복 순서 sync→async / async→sync / sync→async. smoke 실행은 모드별 워밍업 1건+측정 2건만 사용.',
              '', '## 해석', '',
              '- AI HTTP 모의 서버에 3초 지연을 설정한 통제 실험. 실제 AI API 성능 수치가 아님.',
              '- sync는 같은 HTTP API에서 같은 추천 Listener/inbox/저장 처리를 직접 수행하는 테스트 비교 구현. 과거 운영 버전이 아님.',
              '- async는 실제 RabbitEventPublisher → RabbitMQ → RecommendationEventListener 경로.',
              '- 결과 완료는 DB 커밋 후 SurveyListReady 발행 진입 시각. 각 세션의 MySQL 상태·후보 10개·메뉴 내용과 Redis OPEN 상태·후보 ID 정합성 검증.',
              '- 전달 대기는 이벤트 발행 진입부터 추천 서비스 진입까지이며, 순수 브로커 대기시간과 다름.',
              '- 부하 생성기와 API·모의 AI가 같은 JVM/호스트. 네트워크 왕복·브라우저 화면·사용자 행동 개선은 측정하지 않음.',
              '- 접수 응답은 204이며 publisher confirm을 기다리지 않음. 영속 접수 보장·장애 복구 검증으로 해석하지 않음.',
              '- 단일 요청률 2 req/s에서 측정. 최대 처리량·포화 구간·고부하 성능 개선은 주장하지 않음.', '']
    paired = []
    for round_number in sorted(set(r['round'] for r in results)):
        modes = {r['mode']: r for r in results if r['round'] == round_number}
        if set(modes) == {'sync', 'async'} and all(r['valid'] == r['requests'] for r in modes.values()):
            before = modes['sync']['response_p95_ms']
            after = modes['async']['response_p95_ms']
            if before and after is not None:
                paired.append(100 * (before - after) / before)
    if paired and (path / 'SUCCESS').exists() and not smoke:
        lines += ['반복별 HTTP 응답 p95 감소율: ' + ', '.join('{:.2f}%'.format(v) for v in paired) + '.', '',
                  '권장 표현: “AI 호출 지연 3초·2 req/s의 통제 실험에서 동기 비교 구현 대비 재추천 HTTP 응답 대기시간을 단축했다. 결과 저장 완료시간과 모든 요청의 결과 정합성을 함께 확인했다.”', '']
    lines += ['## 실행 환경', '', '```text', environment, '```', '',
              '원시 근거: `samples.csv`, `rounds.csv`, `summary.json`. 재현 절차는 상위 README.md 참조.', '']
    (path / 'results.md').write_text('\n'.join(lines))
    print('\n'.join(lines[:15]))


if __name__ == '__main__':
    main(sys.argv[1])
