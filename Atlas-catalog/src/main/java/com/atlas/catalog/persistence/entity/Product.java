package com.atlas.catalog.persistence.entity;

import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.model.ProductStatus;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapKeyColumn;
import jakarta.persistence.MapKeyEnumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "product")
@Getter
public class Product {
    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID productId;

    /** 변경 순번. 검색 read model의 version-gated upsert 기준이라 JPA가 변경마다 올린다(V43). */
    @Version
    private long version;

    @Column(nullable = false)
    private UUID sellerId;

    @Column(name = "primary_category_id", nullable = false)
    private UUID primaryCategoryId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String name;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ProductStatus status = ProductStatus.ACTIVE;

    @ElementCollection
    @CollectionTable(name = "product_channel_availability", joinColumns = @JoinColumn(name = "product_id"))
    @MapKeyColumn(name = "sales_channel", nullable = false, length = 32)
    @MapKeyEnumerated(EnumType.STRING)
    @Column(name = "available", nullable = false)
    private Map<ProductSalesChannel, Boolean> channelAvailability = defaultChannelAvailability();

    protected Product() { }

    public Product(UUID sellerId, UUID primaryCategoryId, String name, String description) {
        this.sellerId = sellerId;
        this.primaryCategoryId = primaryCategoryId;
        this.name = name;
        this.description = description;
    }

    public void assignPrimaryCategory(UUID primaryCategoryId) {
        this.primaryCategoryId = primaryCategoryId;
    }

    public void updateStatus(ProductStatus status) {
        this.status = status;
    }

    public void updateChannelAvailability(ProductSalesChannel channel, boolean available) {
        channelAvailability.put(channel, available);
    }

    public boolean isOrderableOn(ProductSalesChannel channel) {
        return status == ProductStatus.ACTIVE && channel != null && Boolean.TRUE.equals(channelAvailability.get(channel));
    }

    private static Map<ProductSalesChannel, Boolean> defaultChannelAvailability() {
        Map<ProductSalesChannel, Boolean> availability = new EnumMap<>(ProductSalesChannel.class);
        for (ProductSalesChannel channel : ProductSalesChannel.values()) availability.put(channel, true);
        return availability;
    }
}