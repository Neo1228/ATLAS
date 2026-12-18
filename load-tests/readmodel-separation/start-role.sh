#!/bin/bash
# 역할 JVM 하나를 호스트에서 실행한다(원본 앱과 같은 Atlas-application jar, 역할 설정만 다르다).
#   start-role.sh catalog-search          검색 read model: Kafka consumer(색인), 검색 API, 재색인 트리거, 전용 PostgreSQL
#   start-role.sh settlement-projection   정산 조회 투영: Kafka consumer, 조회 API, 전용 PostgreSQL
# 두 역할 모두 atlas.scheduling.enabled=false 로 @Scheduled worker 전체를 끈다. 앱 DB 는 기동과(검색 역할은) 재색인에만 쓴다.
# 필수 환경: PRIVATE_DIR(jwt, role-token, db-password 파일), ROLE_PORT, APP_PG_PORT, SEARCH_PG_PORT, PROJECTION_PG_PORT,
# KAFKA_PORT, MAIL_SMTP_PORT, ATLAS_APP_JAR. 비밀은 파일에서 읽고 출력하지 않는다.
set -euo pipefail
umask 077
role=${1:?role: catalog-search | settlement-projection}
private=${PRIVATE_DIR:?}
db_password=$(cat "$private/db-password")
token=$(cat "$private/role-token")
bootstrap="127.0.0.1:${KAFKA_PORT:?}"
common=(
  ATLAS_SERVER_ADDRESS=127.0.0.1 ATLAS_SERVER_PORT="${ROLE_PORT:?}"
  ATLAS_DB_URL="jdbc:postgresql://127.0.0.1:${APP_PG_PORT:?}/atlas" ATLAS_DB_USER=atlas ATLAS_DB_PASSWORD="$db_password" ATLAS_DB_POOL_MAX=2
  ATLAS_JWT_SIGNING_SECRET="$(cat "$private/jwt")"
  SPRING_MAIL_HOST=127.0.0.1 SPRING_MAIL_PORT="${MAIL_SMTP_PORT:?}"
  ATLAS_PAYMENT_PROVIDER=disabled PAYPAL_CLIENT_ID=disabled PAYPAL_CLIENT_SECRET=disabled
  ATLAS_SCHEDULING_ENABLED=false ATLAS_LOAD_SHEDDING_ENABLED=false
)
case $role in
  catalog-search)
    role_env=(
      ATLAS_CATALOG_SEARCH_READ_MODEL_ENABLED=true
      ATLAS_CATALOG_SEARCH_READ_MODEL_SERVICE_TOKEN="$token"
      ATLAS_CATALOG_SEARCH_READ_MODEL_DB_URL="jdbc:postgresql://127.0.0.1:${SEARCH_PG_PORT:?}/atlas_search"
      ATLAS_CATALOG_SEARCH_READ_MODEL_DB_USER=atlas_search ATLAS_CATALOG_SEARCH_READ_MODEL_DB_PASSWORD="$db_password"
      ATLAS_CATALOG_SEARCH_READ_MODEL_KAFKA_BOOTSTRAP="$bootstrap"
    ) ;;
  settlement-projection)
    role_env=(
      ATLAS_SETTLEMENT_PROJECTION_ENABLED=true
      ATLAS_SETTLEMENT_PROJECTION_SERVICE_TOKEN="$token"
      ATLAS_SETTLEMENT_PROJECTION_DB_URL="jdbc:postgresql://127.0.0.1:${PROJECTION_PG_PORT:?}/atlas_settlement_projection"
      ATLAS_SETTLEMENT_PROJECTION_DB_USER=atlas_projection ATLAS_SETTLEMENT_PROJECTION_DB_PASSWORD="$db_password"
      ATLAS_SETTLEMENT_PROJECTION_KAFKA_BOOTSTRAP="$bootstrap"
    ) ;;
  *) echo "알 수 없는 역할: $role" >&2; exit 2 ;;
esac
# shellcheck disable=SC2086
exec env -i PATH="$PATH" HOME="$private" JAVA_HOME="${JAVA_HOME:-}" "${common[@]}" "${role_env[@]}" \
  java -Xms256m -Xmx512m ${ROLE_JAVA_OPTS:-} -jar "${ATLAS_APP_JAR:?}" \
  --management.endpoints.web.exposure.include=health,prometheus,metrics
