# Redis Sentinel HA

admission gate용 Redis 단일 노드 SPOF를 줄이는 로컬 Sentinel 구성이다. 정본 재고는 location PostgreSQL이고 Redis는 선택 gate다.

## 구성

- Redis primary 1대, replica 1대
- Sentinel 3대, quorum 2
- master name `atlas-gate`
- RedisInsight `http://127.0.0.1:5540`
- 로컬 host port: primary `16379`, replica `16380`, sentinel `26379`~`26381`

## 실행

```sh
docker compose -p atlas-redis-ha -f infra/redis-ha/compose.yaml up -d
docker exec atlas-redis-sentinel-1 redis-cli -p 26379 \
  sentinel get-master-addr-by-name atlas-gate
```

## 애플리케이션 설정

```yaml
atlas:
  order-inventory-reservation:
    admission-gate:
      enabled: true
      redis-uri: redis://redis-primary:6379
      sentinel:
        enabled: true
        master-id: atlas-gate
        nodes: sentinel-1:26379,sentinel-2:26379,sentinel-3:26379
```

- `sentinel.enabled=false`: 기존 standalone `redis-uri` 연결
- `sentinel.enabled=true`: Sentinel이 알려 준 primary에 `MasterReplica`로 연결
- gate 장애 정책 `fail-open`은 기존 기본값 false 유지

## failover

```sh
docker exec atlas-redis-sentinel-1 redis-cli -p 26379 sentinel failover atlas-gate
```

측정 결과:

- 새 primary 선택, Sentinel 3대가 같은 주소로 수렴
- 이전 primary는 replica로 전환
- RedisInsight Sentinel 연결이 failover 뒤에도 database를 표시

## 한계

- 로컬 단일 호스트: 호스트·랙 장애 격리 불가
- RedisInsight는 Sentinel 주소를 등록하지만, 애플리케이션 e2e 연결은 이 하네스에 미포함
- Sentinel과 Redis Cluster: 별개, 다중 key Lua는 primary 1대에서 실행
- 운영: managed Redis 또는 3 AZ Sentinel·Cluster 구성
