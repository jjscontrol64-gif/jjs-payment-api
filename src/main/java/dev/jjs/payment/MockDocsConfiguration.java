package dev.jjs.payment;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.servers.Server;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springdoc.core.filters.OpenApiMethodFilter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
class MockDocsConfiguration implements WebMvcConfigurer {
    // Boot serves raw WebJars independently of the springdoc UI switch. Do not
    // expose their unconfigured index or initializer, even in documentation mode.
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return false;
            }
        }).addPathPatterns("/webjars/swagger-ui/**");
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "springdoc.api-docs.enabled", havingValue = "true")
    static class MockApi {
        private static final Set<String> METHODS = Set.of("create", "detail", "confirm", "cancel", "reconcile");

        @Bean
        OpenAPI mockOpenApi() {
            return new OpenAPI().servers(List.of(new Server().url("/")))
                    .info(new Info().title("JJS Payment API · 로컬 mock").version("mock")
                            .description("가상 데이터만 사용하세요. 주문 생성 후 응답의 orderId와 id를 구분하세요. "
                                    + "승인에는 매 주문마다 새로운 가상 paymentKey를 입력하세요."));
        }

        @Bean
        OpenApiMethodFilter mockMethods() {
            return method -> (method.getDeclaringClass() == CheckoutController.class && method.getName().equals("checkout"))
                    || (method.getDeclaringClass() == PaymentController.class && METHODS.contains(method.getName()));
        }

        @Bean
        OperationCustomizer mockOperations() {
            return (operation, handler) -> {
                String method = handler.getMethod().getName();
                operation.setSummary(switch (method) {
                    case "checkout" -> "모의 결제 환경 조회";
                    case "create" -> "10,000원 주문 생성";
                    case "detail" -> "주문 상태 및 처리 이력 조회";
                    case "confirm" -> "주문번호와 금액으로 모의 승인";
                    case "cancel" -> "승인된 주문 전액 취소";
                    case "reconcile" -> "기존 거래의 PG 결과 재조회";
                    default -> throw new IllegalArgumentException(method);
                });
                var responses = new ApiResponses();
                operation.setResponses(responses);
                if (method.equals("checkout")) {
                    responses.addApiResponse("200", response("Checkout", "mock 환경과 취소 사유 길이 제한"));
                    return operation;
                }
                if (method.equals("create")) {
                    responses.addApiResponse("201", response("View", "결제 대기 주문 생성"));
                } else {
                    responses.addApiResponse("200", response("View", "현재 상태 반환. 상세 조회에서만 events 배열 제공"));
                    if (!method.equals("detail")) {
                        responses.addApiResponse("202", response("View", "결과 미확정. 같은 거래를 재조회하세요."));
                        responses.addApiResponse("409", response("ErrorBody", "PAYMENT_CONFLICT · 결제 상태 또는 키 충돌"));
                    }
                    responses.addApiResponse("400", response("ErrorBody", method.equals("confirm")
                            ? "INVALID_REQUEST 또는 AMOUNT_MISMATCH" : "INVALID_REQUEST"));
                    responses.addApiResponse("404", response("ErrorBody", "PAYMENT_NOT_FOUND"));
                }
                responses.addApiResponse("503", response("ErrorBody", "STORAGE_UNAVAILABLE · 기존 주문을 조회하세요."));
                return operation;
            };
        }

        private static ApiResponse response(String model, String description) {
            var media = new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + model));
            return new ApiResponse().description(description)
                    .content(new Content().addMediaType("application/json", media));
        }

        @Bean
        OpenApiCustomizer mockSchemas() {
            return api -> {
                var schemas = api.getComponents().getSchemas();
                schemas.putAll(ModelConverters.getInstance(true).read(PaymentController.ErrorBody.class));
                // The controller's JSON creators reject blank text and non-integral amounts.
                Schema<?> confirm = schemas.get("Confirm");
                confirm.addRequiredItem("amount");
                confirm.getProperties().get("amount").setConst(10000);
                nonBlank(confirm, "orderId");
                nonBlank(confirm, "paymentKey");
                Schema<?> cancel = schemas.get("Cancel");
                cancel.setAdditionalProperties(false);
                nonBlank(cancel, "cancelReason");

                Schema<?> checkout = schemas.get("Checkout");
                checkout.getProperties().get("mode").setConst("mock");
                checkout.getProperties().put("clientKey", nullType());
                checkout.getProperties().get("reasonLimit").setConst(200);
                nullable(schemas.get("View"), "operation", "events");
                nullable(schemas.get("Event"), "operationId", "previousStatus");
                for (String name : List.of("View", "Event", "Checkout", "ErrorBody")) {
                    Schema<?> schema = schemas.get(name);
                    schema.getProperties().keySet().forEach(schema::addRequiredItem);
                }
            };
        }

        private static void nonBlank(Schema<?> schema, String name) {
            var field = schema.getProperties().get(name);
            field.setMinLength(1);
            field.setPattern("^[^\\x00]*[^\\s\\x00][^\\x00]*$");
        }

        private static Schema<?> nullType() {
            return new Schema<>().types(Set.of("null"));
        }

        private static void nullable(Schema<?> schema, String... names) {
            for (String name : names) {
                var fields = schema.getProperties();
                fields.put(name, new Schema<>().addAnyOfItem(fields.get(name)).addAnyOfItem(nullType()));
            }
        }
    }
}
