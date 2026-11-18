# load-test — 로컬 재현·부하 측정

외부 유료 API(OpenAI·AWS·사람인·CoolSMS·Kakao)는 전부 더미 키 + `127.0.0.1:9`(닫힌 포트)로 막고 돌린다.
운영 데이터·운영 키는 쓰지 않는다.

## 준비

```bash
docker compose -f load-test/docker-compose.yml up -d --wait   # MySQL 13306 / Redis 16379 (tmpfs, down 하면 사라짐)
./load-test/run-app.sh                                         # 앱 실행 (JAR=<경로> 로 다른 jar 실행 가능)
./load-test/seed.sh 200                                        # 사용자 A/B + A의 공고·자소서 200쌍
```

## 측정

```bash
./load-test/measure.sh <label>             # 면접 시작 한도(동시·TTL) + 공고 목록(SQL 수·k6 size 1/10/20)
ONLY=list ./load-test/measure.sh <label>   # 공고 목록만
./load-test/repro-before.sh <label>        # 소유권·삭제·이어하기·토큰 갱신·토큰/로그 노출 HTTP 재현
```

결과는 `results/<label>/`에 남는다.

| 폴더 | 내용 |
|---|---|
| `before/`, `before-rerun/`, `before-noshowsql/` | 수정 전 jar(`eedbf18`) — k6·HTTP 재현 |
| `after/`, `after-noshowsql/` | 1차 수정 후(1·2·3·4·5·6·8·10·11번) |
| `before-remaining/` | 2차 항목(7·9번, 후처리 트랜잭션, 카카오 로그인)을 고치기 전에 새 테스트를 돌린 결과(JUnit XML) |
| `after-remaining/` | 2차 수정 후 전체 통합 테스트(54개) 결과 |
| `after-remaining-k6/` | 2차 수정 후 k6 재측정(회귀 확인) + 실제 앱에서 재시작 복구 확인(`advice-recovery-e2e.txt`) |
| `before-review/` | 코드 리뷰 지적 9건을 고치기 전에 새 테스트를 돌린 결과 |
| `after-review/` | 코드 리뷰·보안 리뷰 반영 후 전체 통합 테스트(64개) 결과 |
| `after-review-k6/` | 코드 리뷰 반영 후 면접 시작 한도 k6 재확인 + 복구 조회 EXPLAIN |
| `invalid/` | 시드 오류(자소서 0건)로 무효 처리한 측정 |

## 통합 테스트

`./gradlew test`는 위 docker compose 의 MySQL/Redis 를 쓴다(`src/test/resources/application-test.yml`, DB `jobveloper_test`, Redis DB 1).

## 주의

- `jwt.secret`은 이제 저장소에 없다. 실행 시 `--jwt.secret=...`, 환경변수 `JWT_SECRET`, 또는 운영 Parameter Store `/myapp/jwt.secret` 으로 넣어야 한다.
- `run-app.sh`는 기본 설정(`show-sql=true`) 그대로 띄운다. 로그가 커지므로(부하 1회에 수 GB) `load-test/logs/`는 gitignore 되어 있다.
