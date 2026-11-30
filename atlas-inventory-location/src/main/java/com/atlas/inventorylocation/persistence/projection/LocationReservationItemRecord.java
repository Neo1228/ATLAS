package com.atlas.inventorylocation.persistence.projection;

import java.util.UUID;

/**
 * 예약 item 한 줄. bucketNo는 재고를 예약한 버킷 번호로, claim·release·expiry가 같은 버킷을 되돌리는 데 쓴다.
 * 요청을 정규화할 때는 아직 버킷이 없으므로 세 인자 생성자를 쓰고(0은 자리표시자), 버킷이 있는지로
 * 같은 요청인지 비교하지 않는다.
 */
public record LocationReservationItemRecord(UUID sellerId, String skuId, int bucketNo, int quantity) {
    public LocationReservationItemRecord(UUID sellerId, String skuId, int quantity) {
        this(sellerId, skuId, 0, quantity);
    }
}
