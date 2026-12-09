package com.example.spring_course.camel.route;

import com.example.spring_course.camel.model.ProductAuditRecord;
import com.example.spring_course.kafka.model.ProductEvent;
import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.dataformat.JsonLibrary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

@Component
@ConditionalOnProperty(name = "app.camel.enabled", havingValue = "true")
public class ProductEventCamelRoute extends RouteBuilder {

    @Override
    public void configure() {
        errorHandler(deadLetterChannel(
                "file:{{app.camel.audit-directory}}/errors?fileName=camel-errors.log&fileExist=Append")
                .useOriginalMessage()
                .maximumRedeliveries(2)
                .redeliveryDelay(1_000)
                .useExponentialBackOff()
                .backOffMultiplier(2));

        onException(IllegalArgumentException.class)
                .handled(true)
                .log(LoggingLevel.WARN,
                        "Evento scartato per validazione (productId=${header.productId}): ${exception.message}")
                .marshal().json(JsonLibrary.Jackson)
                .to("file:{{app.camel.audit-directory}}/rejected?fileName=${header.productId}-${header.eventId}-rejected.json&fileExist=Override");

        // ROUTE PRINCIPALE
        from("kafka:{{app.kafka.topic.product-events}}"
                + "?brokers={{spring.kafka.bootstrap-servers}}"
                + "&groupId={{app.camel.kafka.group-id}}"
                + "&autoOffsetReset=earliest"
                + "&keyDeserializer=org.apache.kafka.common.serialization.StringDeserializer"
                + "&valueDeserializer=org.apache.kafka.common.serialization.StringDeserializer"
                + "&consumersCount=1")
                .routeId("product-events-content-based-router")
                .log(LoggingLevel.INFO, "Camel received raw ProductEvent JSON: ${body}")
                .unmarshal().json(JsonLibrary.Jackson, ProductEvent.class)
                .process(exchange -> {
                    ProductEvent event = exchange.getMessage().getBody(ProductEvent.class);

                    if (event != null) {
                        // Header standard
                        exchange.getMessage().setHeader("camelEventType", event.eventType().name());
                        exchange.getMessage().setHeader("productId", event.productId());
                        exchange.getMessage().setHeader("eventId", event.eventId());
                        exchange.getMessage().setHeader("productPrice", event.price());

                        String category = (event.category() != null && !event.category().isBlank())
                                ? event.category().trim().toLowerCase()
                                : "uncategorized";
                        exchange.getMessage().setHeader("productCategory", category);

                        exchange.getMessage().setHeader(
                                Exchange.FILE_NAME,
                                event.productId() + "-" + event.eventId() + ".json");

                        if (event.price() != null && event.price().compareTo(BigDecimal.ZERO) < 0) {
                            throw new IllegalArgumentException("Prezzo negativo non ammesso: " + event.price());
                        }

                        ProductAuditRecord auditRecord = new ProductAuditRecord(
                                event.eventId(),
                                event.productId(),
                                event.eventType(),
                                event.occurredAt()
                        );
                        exchange.getMessage().setBody(auditRecord);
                    }
                })
                .wireTap("direct:high-value-audit")
                .wireTap("direct:category-audit")
                .choice()
                    .when(header("camelEventType").isEqualTo("CREATED"))
                        .log(LoggingLevel.INFO,
                                "Camel routing CREATED event for product ${header.productId}")
                        .marshal().json(JsonLibrary.Jackson)
                        .multicast()
                        .to("file:{{app.camel.audit-directory}}/created?fileExist=Override")
                        .to("log:com.example.spring_course.camel.audit.created?level=INFO&showBody=true&showHeaders=false")
                        .endChoice()
                    .when(header("camelEventType").isEqualTo("UPDATED"))
                        .log(LoggingLevel.INFO,
                                "Camel routing UPDATED event for product ${header.productId}")
                        .marshal().json(JsonLibrary.Jackson)
                        .to("file:{{app.camel.audit-directory}}/updated?fileExist=Override")
                    .when(header("camelEventType").isEqualTo("DELETED"))
                        .log(LoggingLevel.INFO,
                                "Camel routing DELETED event for product ${header.productId}")
                        .marshal().json(JsonLibrary.Jackson)
                        .to("file:{{app.camel.audit-directory}}/deleted?fileExist=Override")
                    .otherwise()
                        .log(LoggingLevel.WARN,
                                "Unknown ProductEvent type '${header.camelEventType}' for product ${header.productId}")
                        .marshal().json(JsonLibrary.Jackson)
                        .to("file:{{app.camel.audit-directory}}/unknown?fileExist=Override")
                .end();

        from("direct:high-value-audit")
                .routeId("product-events-high-value-filter")
                .filter(simple("${header.productPrice} != null && ${header.productPrice} > 1000"))
                    .log(LoggingLevel.INFO,
                            "High-value product detected (${header.productPrice}) for product ${header.productId}")
                    .marshal().json(JsonLibrary.Jackson)
                    .to("file:{{app.camel.audit-directory}}/high-value?fileExist=Override")
                .end();

        from("direct:category-audit")
                .routeId("product-events-category-router")
                .choice()
                    .when(header("productCategory").isEqualTo("tv"))
                        .marshal().json(JsonLibrary.Jackson)
                        .to("file:{{app.camel.audit-directory}}/categories/tv?fileExist=Override")
                    .when(header("productCategory").isEqualTo("notebook"))
                        .marshal().json(JsonLibrary.Jackson)
                        .to("file:{{app.camel.audit-directory}}/categories/notebook?fileExist=Override")
                .otherwise()
                    .log(LoggingLevel.DEBUG, "Category '${header.productCategory}' non soggetta ad audit specifico")
                .end();
    }
}