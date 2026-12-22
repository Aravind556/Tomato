package com.tomato.live.orders.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.orders.dto.OrderDtos.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderDtos;
import com.tomato.live.orders.service.NormalizedOrder.LineItem;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/** Lenient parsing, defaults, bean validation and request-hash stability of the create body. */
class NormalizedOrderTest {

    /** Same rules as JacksonConfig (snake_case, unknown fields ignored, case-insensitive enums). */
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .build();

    private static ValidatorFactory factory;
    private static Validator validator;

    private static final String R = "6f1d2c3b-4a59-4e8f-9a0b-1c2d3e4f5a6b";

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static CreateOrderRequest parse(String json) {
        return MAPPER.readValue(json, CreateOrderRequest.class);
    }

    private static NormalizedOrder normalize(String json) {
        return NormalizedOrder.from(parse(json));
    }

    private static Set<String> violations(String json) {
        return validator.validate(parse(json)).stream()
                .map(ConstraintViolation::getPropertyPath).map(Object::toString).collect(Collectors.toSet());
    }

    @Test
    void onlyRestaurantIdIsRequiredAndItemsDefaultToOneMeal() {
        NormalizedOrder n = normalize("{\"restaurant_id\":\"" + R + "\"}");
        assertThat(n.restaurantId()).isEqualTo(UUID.fromString(R));
        assertThat(n.items()).containsExactly(new LineItem("Meal", null, 1, new java.math.BigDecimal("200.00")));
        assertThat(n.hasDropoff()).isFalse();
        assertThat(n.dropoffAddress()).isNull();
        assertThat(normalize("{\"restaurant_id\":\"" + R + "\",\"items\":[]}")).isEqualTo(n);
        assertThat(violations("{\"restaurant_id\":\"" + R + "\"}")).isEmpty();
        assertThat(violations("{}")).containsExactly("restaurantId");
    }

    @Test
    void itemDefaultsAndAliases() {
        NormalizedOrder n = normalize("""
                {"restaurant_id":"%s","items":[
                  {"name":"  Dosa ","quantity":2,"price":120},
                  {"menu_item_id":"m-42","unit_price":"99.5"},
                  {"menu_item_id":7},
                  {"name":"Tea","qty":3,"unit_price":10.005}
                ]}""".formatted(R));
        assertThat(n.items()).extracting(LineItem::name).containsExactly("Dosa", "Item m-42", "Item 7", "Tea");
        assertThat(n.items()).extracting(LineItem::menuItemId).containsExactly(null, "m-42", "7", null);
        assertThat(n.items()).extracting(LineItem::qty).containsExactly(2, 1, 1, 3);
        assertThat(n.items()).extracting(i -> i.unitPrice().toPlainString())
                .containsExactly("120.00", "99.50", "200.00", "10.01");
        assertThat(n.items().getFirst().lineTotal()).isEqualByComparingTo("240.00");
        assertThat(n.itemsJson()).isEqualTo("[{\"name\":\"Dosa\",\"qty\":2,\"unit_price\":120.00},"
                + "{\"name\":\"Item m-42\",\"menu_item_id\":\"m-42\",\"qty\":1,\"unit_price\":99.50},"
                + "{\"name\":\"Item 7\",\"menu_item_id\":\"7\",\"qty\":1,\"unit_price\":200.00},"
                + "{\"name\":\"Tea\",\"qty\":3,\"unit_price\":10.01}]");
    }

    @Test
    void dropoffAliasesAndCoordinateAliases() {
        NormalizedOrder delivery = normalize("""
                {"restaurant_id":"%s","delivery":{"lat":12.98,"lng":77.6,"address":" 1 MG Road "}}""".formatted(R));
        NormalizedOrder dropoff = normalize("""
                {"restaurant_id":"%s","dropoff":{"lat":12.98,"lon":77.60,"address":"1 MG Road"}}""".formatted(R));
        NormalizedOrder location = normalize("""
                {"restaurant_id":"%s","delivery_location":{"latitude":12.98,"longitude":77.6,"address":"1 MG Road"}}"""
                .formatted(R));
        for (NormalizedOrder n : new NormalizedOrder[] {delivery, dropoff, location}) {
            assertThat(n.hasDropoff()).isTrue();
            assertThat(n.dropoffLat()).isEqualTo(12.98);
            assertThat(n.dropoffLng()).isEqualTo(77.6);
            assertThat(n.dropoffAddress()).isEqualTo("1 MG Road");
        }
        assertThat(dropoff.requestHash()).isEqualTo(delivery.requestHash()).isEqualTo(location.requestHash());
    }

    @Test
    void latWithoutLngIsAValidationError() {
        assertThatThrownBy(() -> normalize("{\"restaurant_id\":\"" + R + "\",\"delivery\":{\"lat\":12.9}}"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> normalize("{\"restaurant_id\":\"" + R + "\",\"dropoff\":{\"lon\":77.5}}"))
                .isInstanceOf(ApiException.class);
        // address alone is fine: the coordinates are then generated
        NormalizedOrder addressOnly = normalize("{\"restaurant_id\":\"" + R + "\",\"delivery\":{\"address\":\"Gate 2\"}}");
        assertThat(addressOnly.hasDropoff()).isFalse();
        assertThat(addressOnly.dropoffAddress()).isEqualTo("Gate 2");
    }

    @Test
    void beanValidationRanges() {
        String base = "{\"restaurant_id\":\"" + R + "\",";
        assertThat(violations(base + "\"items\":[{\"qty\":0}]}")).containsExactly("items[0].qty");
        assertThat(violations(base + "\"items\":[{\"qty\":51}]}")).containsExactly("items[0].qty");
        assertThat(violations(base + "\"items\":[{\"qty\":50,\"price\":0}]}")).isEmpty();
        assertThat(violations(base + "\"items\":[{\"price\":-0.01}]}")).containsExactly("items[0].unitPrice");
        assertThat(violations(base + "\"items\":[{\"price\":100000.01}]}")).containsExactly("items[0].unitPrice");
        assertThat(violations(base + "\"delivery\":{\"lat\":90.5,\"lng\":0}}")).containsExactly("delivery.lat");
        assertThat(violations(base + "\"delivery\":{\"lat\":0,\"lng\":-180.5}}")).containsExactly("delivery.lng");
        assertThat(violations(base + "\"delivery\":{\"lat\":-90,\"lng\":180}}")).isEmpty();
        String tooMany = "{\"qty\":1}," .repeat(OrderDtos.MAX_ITEMS) + "{\"qty\":1}";
        assertThat(violations(base + "\"items\":[" + tooMany + "]}")).containsExactly("items");
    }

    @Test
    void hashIgnoresFieldOrderAliasesFormattingAndUnknownFields() {
        String a = """
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6}}""".formatted(R);
        String b = """
                {"note":"ignored","delivery_location":{"lng":77.60,"latitude":12.980},
                 "items":[{"unit_price":"120.00","qty":2,"name":" Dosa "}],"restaurant_id":"%s"}""".formatted(R);
        String hash = normalize(a).requestHash();
        assertThat(hash).matches("[0-9a-f]{64}");
        assertThat(normalize(b).requestHash()).isEqualTo(hash);
        assertThat(normalize(a).requestHash()).as("stable across calls").isEqualTo(hash);
        // the defaulted qty / price equal the explicit defaults
        assertThat(normalize("{\"restaurant_id\":\"" + R + "\",\"items\":[{\"name\":\"Meal\"}]}").requestHash())
                .isEqualTo(normalize("{\"restaurant_id\":\"" + R + "\"}").requestHash());
    }

    @Test
    void hashIgnoresUuidCaseAndEveryWayOfWritingTheSamePriceAndQuantity() {
        String hash = normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"unit_price":120.00}]}""".formatted(R))
                .requestHash();
        for (String variant : new String[] {
                "{\"restaurant_id\":\"%s\",\"items\":[{\"name\":\"Dosa\",\"quantity\":2,\"price\":120}]}",
                "{\"restaurantId\":\"%s\",\"items\":[{\"name\":\"Dosa\",\"qty\":2,\"unitPrice\":\"120\"}]}",
                "{\"restaurant_id\":\"%s\",\"items\":[{\"name\":\"Dosa\",\"qty\":2,\"price\":1.2E2}]}",
                "{\"restaurant_id\":\"%s\",\"items\":[{\"name\":\"Dosa\",\"qty\":2,\"price\":120.000}]}"}) {
            assertThat(normalize(variant.formatted(R)).requestHash()).as(variant).isEqualTo(hash);
            assertThat(normalize(variant.formatted(R.toUpperCase())).requestHash()).as("upper-case id").isEqualTo(hash);
        }
    }

    @Test
    void hashChangesWithAnyMeaningfulField() {
        String base = normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6}}""".formatted(R)).requestHash();
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":3,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6}}""".formatted(R)).requestHash()).isNotEqualTo(base);
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":121}],
                 "delivery":{"lat":12.98,"lng":77.6}}""".formatted(R)).requestHash()).isNotEqualTo(base);
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Idli","qty":2,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6}}""".formatted(R)).requestHash()).isNotEqualTo(base);
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.99,"lng":77.6}}""".formatted(R)).requestHash()).isNotEqualTo(base);
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6,"address":"x"}}""".formatted(R)).requestHash()).isNotEqualTo(base);
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}]}""".formatted(R)).requestHash())
                .isNotEqualTo(base);
        assertThat(normalize("""
                {"restaurant_id":"%s","items":[{"name":"Dosa","qty":2,"price":120}],
                 "delivery":{"lat":12.98,"lng":77.6}}""".formatted(UUID.randomUUID())).requestHash()).isNotEqualTo(base);
    }
}
