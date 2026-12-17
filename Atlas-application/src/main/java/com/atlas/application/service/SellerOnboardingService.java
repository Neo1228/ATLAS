package com.atlas.application.service;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.account.service.AccountService;
import com.atlas.catalog.service.SellerService;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class SellerOnboardingService {
    private final SellerService sellers;
    private final AccountService accounts;

    public SellerOnboardingService(SellerService sellers, AccountService accounts) {
        this.sellers = sellers;
        this.accounts = accounts;
    }

    /**
     * Seller를 catalog transaction에서 먼저 확정한 뒤 account transaction에서 연결한다.
     * 두 모듈 쓰기를 한 transaction에 묶지 않는다. seller_account가 Seller를 참조하므로 순서는 고정이다.
     * 연결 전에 실패하면 소유 계정이 없는 Seller 행만 남는다. 이 행은 어떤 계정도 소유하지 않아
     * 판매·정산 경로에서 쓰이지 않으며, 호출자가 재시도하면 새 Seller를 만들어 연결한다.
     */
    public CatalogResponse.Seller createSeller(UUID accountId) {
        CatalogResponse.Seller seller = sellers.createSeller();
        accounts.linkSeller(accountId, seller.sellerId());
        return seller;
    }
}
