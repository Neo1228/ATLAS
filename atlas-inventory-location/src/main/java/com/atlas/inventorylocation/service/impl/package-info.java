/**
 * ATLAS atlas-inventory-location 모듈의 com.atlas.inventorylocation.service.impl 패키지.
 *
 * <p>모듈 책임: location별 독립 runtime과 예약·claim·release.
 *
 * <p>패키지 책임:
 * service 구현, transaction, 외부 provider 호출 조립을 둔다.
 *
 * <p>의존 규칙:
 * <ul>
 *   <li>controller는 service 계약만 호출한다.</li>
 *   <li>service는 repository와 provider 계약에 의존한다.</li>
 *   <li>persistence 타입은 API response로 직접 노출하지 않는다.</li>
 *   <li>모듈 밖 타입은 소유 모듈의 공개 계약만 사용한다.</li>
 * </ul>
 *
 * <p>금지:
 * <ul>
 *   <li>다른 모듈의 repository·persistence 내부 타입 직접 사용.</li>
 *   <li>controller의 business logic과 repository의 service logic.</li>
 *   <li>이 package 밖으로 새는 mutable singleton state.</li>
 * </ul>
 *
 * <p>구조 기준:
 * <ul>
 *   <li>계층 어휘는 controller, dto, service, service.impl, repository, persistence, provider, config, security, exception, model을 쓴다.</li>
 *   <li>패키지 이름과 실제 책임이 다르면 이동 전에 ArchUnit과 ModuleBoundaryTest를 갱신한다.</li>
 *   <li>이 문서는 동작 계약이 아니라 구조 계약이다. API·transaction·lock 계약은 소유 클래스의 Javadoc과 test가 정본이다.</li>
 * </ul>
 *
 * <p>검증:
 * <ul>
 *   <li>ModuleBoundaryTest와 ArchUnit layered rule을 우선한다.</li>
 *   <li>새 의존이 필요하면 ADR 또는 package 문서에 근거를 남긴다.</li>
 *   <li>이 package-info는 build 결과를 바꾸지 않는다.</li>
 * </ul>
 */
package com.atlas.inventorylocation.service.impl;
