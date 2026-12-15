package com.atlas.application.controller.catalog;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.application.exception.GlobalExceptionHandler;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.catalog.service.ProductService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ProductControllerPaginationTest {

    private final ProductService service = mock(ProductService.class);
    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ProductController(service))
            .setControllerAdvice(new GlobalExceptionHandler(new StaticListableBeanFactory().getBeanProvider(MeterRegistry.class)))
            .build();
    private final UUID sellerId = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final UUID categoryId = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private final String cursor = "invalid-cursor";
    private final CatalogException invalidCursor = new CatalogException(
            CatalogException.Code.INVALID_REQUEST, "Invalid product cursor");

    @Test
    void invalidCursorFromGlobalListingMapsToBadRequest() throws Exception {
        when(service.listProductsPage(null, null, null, null, null, null, cursor)).thenThrow(invalidCursor);

        mockMvc.perform(get("/api/products").param("cursor", cursor))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.detail").value("요청 정보를 확인해 주세요."));
    }

    @Test
    void invalidCursorFromSellerListingMapsToBadRequest() throws Exception {
        when(service.listSellerProductsPage(sellerId, null, null, null, cursor)).thenThrow(invalidCursor);

        mockMvc.perform(get("/api/sellers/{sellerId}/products", sellerId).param("cursor", cursor))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.detail").value("요청 정보를 확인해 주세요."));
    }

    @Test
    void categoryFilterWithoutSellerMapsCatalogValidationToBadRequest() throws Exception {
        when(service.listProductsPage(null, categoryId, null, null, null, null, null))
                .thenThrow(new CatalogException(CatalogException.Code.INVALID_REQUEST,
                        "Category filter requires seller scope"));

        mockMvc.perform(get("/api/products").param("categoryId", categoryId.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        verify(service).listProductsPage(null, categoryId, null, null, null, null, null);
    }

    @Test
    void passesInclusivePriceBoundsToCatalogService() throws Exception {
        when(service.listProductsPage(null, null, null, 10_000L, 50_000L, 20, null))
                .thenReturn(new CatalogResponse.ProductListingPage(List.of(), null));

        mockMvc.perform(get("/api/products")
                        .param("minPriceWon", "10000")
                        .param("maxPriceWon", "50000")
                        .param("limit", "20"))
                .andExpect(status().isOk());

        verify(service).listProductsPage(null, null, null, 10_000L, 50_000L, 20, null);
    }
}