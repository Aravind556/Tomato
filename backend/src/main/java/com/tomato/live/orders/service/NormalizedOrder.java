package com.tomato.live.orders.service;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.dto.OrderDtos.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderDtos.ItemRequest;
import com.tomato.live.orders.dto.OrderDtos.LocationRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/**
 * A create request after the lenient defaults are applied: items defaulted and re-scaled, names trimmed,
 * dropoff aliases resolved. {@code dropoffLat}/{@code dropoffLng} are null when the caller gave no
 * coordinates (the service then picks a random point, which is NOT part of {@link #requestHash()}, so a
 * retry of the same body still matches). Pure: no I/O.
 */
public record NormalizedOrder(UUID restaurantId, List<LineItem> items, Double dropoffLat, Double dropoffLng,
                              String dropoffAddress) {

    public static final String DEFAULT_ITEM_NAME = "Meal";
    public static final BigDecimal DEFAULT_UNIT_PRICE = new BigDecimal("200.00");

    /** Fixed-shape mapper for the canonical hash and the stored items (independent of the web mapper config). */
    private static final JsonMapper CANONICAL = JsonMapper.builder().build();

    public record LineItem(String name, String menuItemId, int qty, BigDecimal unitPrice) {

        public BigDecimal lineTotal() {
            return unitPrice.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            if (menuItemId != null) {
                m.put("menu_item_id", menuItemId);
            }
            m.put("qty", qty);
            m.put("unit_price", unitPrice);
            return m;
        }
    }

    public static NormalizedOrder from(CreateOrderRequest request) {
        List<LineItem> items = new ArrayList<>();
        if (request.items() == null || request.items().isEmpty()) {
            items.add(new LineItem(DEFAULT_ITEM_NAME, null, 1, DEFAULT_UNIT_PRICE));
        } else {
            for (ItemRequest item : request.items()) {
                items.add(normalize(item));
            }
        }
        LocationRequest d = request.delivery();
        Double lat = d == null ? null : d.lat();
        Double lng = d == null ? null : d.lng();
        if ((lat == null) != (lng == null)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Request validation failed",
                    Map.of("fields", List.of(Map.of("field", lat == null ? "delivery.lat" : "delivery.lng",
                            "message", "lat and lng must be given together"))));
        }
        String address = d == null ? null : blankToNull(d.address());
        return new NormalizedOrder(request.restaurantId(), List.copyOf(items), lat, lng, address);
    }

    private static LineItem normalize(ItemRequest item) {
        String menuItemId = blankToNull(item.menuItemId());
        String name = blankToNull(item.name());
        if (name == null) {
            name = menuItemId != null ? "Item " + menuItemId : "Item";
        }
        int qty = item.qty() == null ? 1 : item.qty();
        BigDecimal price = item.unitPrice() == null ? DEFAULT_UNIT_PRICE : item.unitPrice();
        return new LineItem(name, menuItemId, qty, price.setScale(2, RoundingMode.HALF_UP));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    public boolean hasDropoff() {
        return dropoffLat != null;
    }

    /** The items as stored in {@code orders.items}: {@code [{"name","menu_item_id"?,"qty","unit_price"}]}. */
    public String itemsJson() {
        return CANONICAL.writeValueAsString(items.stream().map(LineItem::toMap).toList());
    }

    /**
     * SHA-256 (hex) of the canonical form: restaurant id, normalized items (money as 2-dp strings) and the
     * dropoff exactly as given (null when none was given). Key order is fixed, so equal requests hash equally
     * whatever the field order, aliases or number formatting of the body.
     */
    public String requestHash() {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("restaurant_id", restaurantId.toString());
        List<Map<String, Object>> canonicalItems = new ArrayList<>();
        for (LineItem i : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", i.name());
            m.put("menu_item_id", i.menuItemId());
            m.put("qty", i.qty());
            m.put("unit_price", i.unitPrice().toPlainString());
            canonicalItems.add(m);
        }
        canonical.put("items", canonicalItems);
        if (dropoffLat == null && dropoffAddress == null) {
            canonical.put("dropoff", null);
        } else {
            Map<String, Object> dropoff = new LinkedHashMap<>();
            dropoff.put("lat", dropoffLat);
            dropoff.put("lng", dropoffLng);
            dropoff.put("address", dropoffAddress);
            canonical.put("dropoff", dropoff);
        }
        return sha256Hex(CANONICAL.writeValueAsString(canonical));
    }

    static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
