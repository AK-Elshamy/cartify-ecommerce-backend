package com.elshamy.cartify.service.payment;

import com.elshamy.cartify.dtos.OrderDTO;
import com.elshamy.cartify.dtos.PaymentDTO;
import com.elshamy.cartify.exception.ResourceNotFoundException;
import com.elshamy.cartify.model.Order;
import com.elshamy.cartify.model.OrderStatus;
import com.elshamy.cartify.model.Payment;
import com.elshamy.cartify.model.PaymentStatus;
import com.elshamy.cartify.repository.OrderRepository;
import com.elshamy.cartify.repository.PaymentRepository;
import com.elshamy.cartify.service.order.IOrderService;
import com.elshamy.cartify.service.payment.strategy.PaymentStrategy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

@Service
public class PaymentServiceImpl implements IPaymentService {

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final IOrderService orderService;
    private final List<PaymentStrategy> paymentStrategies;
    private final TransactionTemplate transactionTemplate;

    @Value("${application.payment.webhook-secret}")
    private String expectedWebhookSecret;

    public PaymentServiceImpl(
            PaymentRepository paymentRepository,
            OrderRepository orderRepository,
            IOrderService orderService,
            List<PaymentStrategy> paymentStrategies,
            PlatformTransactionManager transactionManager
    ) {
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.paymentStrategies = paymentStrategies;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * Idempotent payment initiation.
     *
     * <p>The lookup alone cannot make this safe: two requests carrying the same
     * idempotency key can both read "no payment yet" before either one inserts. The
     * database's unique index on {@code payments.idempotency_key} is what actually
     * decides the race, so the losing insert is caught here and answered with the
     * payment the winning request created, exactly as if it had found it in the
     * lookup. The write runs inside its own transaction because a failed insert
     * poisons it: the recovery read needs a fresh one.</p>
     */
    @Override
    public PaymentDTO.PaymentResponse initiatePayment(Long userId, PaymentDTO.InitiatePaymentRequest request) {
        try {
            return transactionTemplate.execute(status -> initiatePaymentInTransaction(userId, request));
        } catch (DataIntegrityViolationException duplicateIdempotencyKey) {
            // PostgreSQL only reports the unique violation after the winner's transaction
            // has committed, so the payment it wrote is visible to this read.
            PaymentDTO.PaymentResponse winner = transactionTemplate.execute(
                    status -> findExistingPayment(userId, request.idempotencyKey()));
            if (winner == null) {
                throw duplicateIdempotencyKey;
            }
            return winner;
        }
    }

    private PaymentDTO.PaymentResponse initiatePaymentInTransaction(
            Long userId,
            PaymentDTO.InitiatePaymentRequest request
    ) {
        PaymentDTO.PaymentResponse existingPayment = findExistingPayment(userId, request.idempotencyKey());
        if (existingPayment != null) {
            return existingPayment;
        }

        Order order = orderRepository.findByIdAndUserId(request.orderId(), userId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with id: " + request.orderId()));

        if (order.getStatus() != OrderStatus.PENDING) {
            throw new IllegalArgumentException(
                    "Payment can only be initiated for PENDING orders. Current status: " + order.getStatus()
            );
        }


        PaymentStrategy strategy = paymentStrategies.stream()
                .filter(s -> s.supports(request.paymentMethod()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unsupported payment method: " + request.paymentMethod()
                ));

        Payment payment = new Payment();
        payment.setOrder(order);
        payment.setPaymentMethod(request.paymentMethod());
        payment.setIdempotencyKey(request.idempotencyKey());
        payment.setAmount(order.getTotalAmount());
        payment.setTransactionReference("TXN-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase());

        strategy.process(payment);

        orderRepository.save(order);
        // Flushed here rather than at commit so a lost idempotency race surfaces as a
        // DataIntegrityViolationException this method can recover from.
        Payment savedPayment = paymentRepository.saveAndFlush(payment);

        return PaymentDTO.PaymentResponse.from(savedPayment);
    }

    private PaymentDTO.PaymentResponse findExistingPayment(Long userId, String idempotencyKey) {
        return paymentRepository.findByIdempotencyKey(idempotencyKey)
                .map(payment -> {
                    if (!payment.getOrder().getUser().getId().equals(userId)) {
                        throw new AccessDeniedException("Idempotency key belongs to another user");
                    }
                    return PaymentDTO.PaymentResponse.from(payment);
                })
                .orElse(null);
    }

    @Override
    @Transactional
    public PaymentDTO.PaymentResponse handleWebhook(String webhookSecret, PaymentDTO.WebhookRequest request) {

        if (webhookSecret == null || !webhookSecret.equals(expectedWebhookSecret)) {
            throw new AccessDeniedException("Invalid webhook signature");
        }

        Payment payment = paymentRepository.findByTransactionReference(request.transactionReference())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Payment not found with transaction reference: " + request.transactionReference()
                ));


        if (payment.getStatus() != PaymentStatus.PENDING) {
            return PaymentDTO.PaymentResponse.from(payment);
        }

        Order order = payment.getOrder();

        if (request.status() == PaymentStatus.SUCCEEDED) {
            payment.setStatus(PaymentStatus.SUCCEEDED);
            order.setStatus(OrderStatus.CONFIRMED);
            orderRepository.save(order);
        } else if (request.status() == PaymentStatus.FAILED) {
            payment.setStatus(PaymentStatus.FAILED);
            orderService.updateOrderStatus(
                    order.getId(),
                    new OrderDTO.UpdateOrderStatusRequest(OrderStatus.CANCELLED)
            );
        } else {
            throw new IllegalArgumentException("Unsupported webhook status: " + request.status());
        }

        return PaymentDTO.PaymentResponse.from(paymentRepository.save(payment));
    }

    @Override
    @Transactional(readOnly = true)
    public List<PaymentDTO.PaymentResponse> getOrderPayments(Long userId, Long orderId) {
        return paymentRepository.findByOrderIdAndOrderUserId(orderId, userId).stream()
                .map(PaymentDTO.PaymentResponse::from)
                .toList();
    }
}
