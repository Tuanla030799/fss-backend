package com.fss.backend.sales.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * {@code contactLink} is optional free text: a Facebook link, a Zalo number or any other way to reach the customer. The
 * size limits keep junk requests from storing arbitrarily large documents.
 */
public record CreateOrderRequest(UUID customerId, @NotBlank @Size(max = 100) String customerName,
                                 @NotBlank @Size(max = 30) String customerPhone, @Size(max = 254) String customerEmail,
                                 @Size(max = 300) String contactLink,
                                 @NotBlank @Size(max = 500) String shippingAddress, @Size(max = 1000) String note,
                                 @Size(max = 64) String couponCode,
                                 @Size(max = 50) String paymentMethod, @Size(max = 50) String shippingMethod,
                                 @DecimalMin("0.00") BigDecimal shippingFee,
                                 @NotEmpty @Size(max = 50) List<@Valid CreateOrderItemRequest> items) {}
