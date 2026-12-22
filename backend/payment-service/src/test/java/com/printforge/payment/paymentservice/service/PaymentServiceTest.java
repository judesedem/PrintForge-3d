package com.printforge.payment.paymentservice.service;

import com.printforge.payment.entity.User;
import com.printforge.payment.estimateservice.model.Estimate;
import com.printforge.payment.estimateservice.repository.EstimateRepository;
import com.printforge.payment.marketplaceservice.model.DesignListing;
import com.printforge.payment.marketplaceservice.model.DesignRequest;
import com.printforge.payment.marketplaceservice.repository.DesignListingRepository;
import com.printforge.payment.marketplaceservice.repository.DesignRequestRepository;
import com.printforge.payment.notificationservice.service.NotificationService;
import com.printforge.payment.paymentservice.exception.DuplicatePaymentException;
import com.printforge.payment.paymentservice.exception.PaymentFailedException;
import com.printforge.payment.paymentservice.exception.PaymentNotFoundException;
import com.printforge.payment.paymentservice.model.Payment;
import com.printforge.payment.paymentservice.repository.PaymentRepository;
import com.printforge.payment.paymentservice.repository.WithdrawalRepository;
import com.printforge.payment.queueservice.model.PrintJob;
import com.printforge.payment.queueservice.repository.PrintJobRepository;
import com.printforge.payment.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.util.HexFormat;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Unit tests with fake data: no database, and nothing is ever sent to Paystack. */
class PaymentServiceTest {

    private static final String SECRET = "test-secret";
    private static final String REFERENCE = "PF-TEST";
    private static final long STUDENT = 7L;
    private static final long DESIGNER = 9L;

    private PaymentRepository payments;
    private EstimateRepository estimates;
    private DesignListingRepository listings;
    private DesignRequestRepository requests;
    private PrintJobRepository jobs;
    private UserRepository users;
    private WithdrawalRepository withdrawals;
    private PaymentService service;

    @BeforeEach
    void setUp() {
        payments = mock(PaymentRepository.class);
        estimates = mock(EstimateRepository.class);
        listings = mock(DesignListingRepository.class);
        requests = mock(DesignRequestRepository.class);
        jobs = mock(PrintJobRepository.class);
        users = mock(UserRepository.class);
        withdrawals = mock(WithdrawalRepository.class);
        PaymentService real = new PaymentService(payments, estimates, listings, requests, jobs,
                mock(NotificationService.class), users, withdrawals);
        ReflectionTestUtils.setField(real, "paystackSecretKey", SECRET);
        service = spy(real);
        doNothing().when(service).verifyWithPaystack(any());

        when(payments.save(any(Payment.class))).thenAnswer(call -> call.getArgument(0));
        when(jobs.save(any(PrintJob.class))).thenAnswer(call -> {
            PrintJob job = call.getArgument(0);
            job.setId(50L);
            return job;
        });
    }

    private Payment pendingPayment() {
        Estimate estimate = new Estimate();
        estimate.setUserId(STUDENT);
        estimate.setFileId(3L);
        estimate.setMaterialType("PETG");
        estimate.setQuality("HIGH");
        estimate.setQuantity(2);
        estimate.setInfillPercent(20);
        when(estimates.findById(5L)).thenReturn(Optional.of(estimate));

        Payment payment = new Payment();
        payment.setId(1L);
        payment.setUserId(STUDENT);
        payment.setEstimateId(5L);
        payment.setAmount(new BigDecimal("30.00"));
        payment.setStatus("PENDING");
        when(payments.findByPaystackReference(REFERENCE)).thenReturn(Optional.of(payment));
        when(payments.findById(1L)).thenReturn(Optional.of(payment));
        return payment;
    }

    private User userWithWallet(long id, String balance) {
        User user = new User();
        user.setUserId(id);
        user.setWalletBalance(new BigDecimal(balance));
        user.setTotalEarnings(new BigDecimal(balance));
        when(users.findById(id)).thenReturn(Optional.of(user));
        return user;
    }

    private static String event(String type) {
        return "{\"event\":\"" + type + "\",\"data\":{\"reference\":\"" + REFERENCE + "\"}}";
    }

    private static String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(SECRET.getBytes(), "HmacSHA512"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void sendWebhook(String type) {
        service.handleWebhook(event(type), sign(event(type)));
    }

    private static void assertAmount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    @Test
    void webhookWithoutAValidSignatureIsRejected() {
        String body = event("charge.success");
        String signatureOfAnotherBody = sign(event("charge.failed"));

        assertThrows(PaymentFailedException.class, () -> service.handleWebhook(body, null));
        assertThrows(PaymentFailedException.class, () -> service.handleWebhook(body, "forged"));
        assertThrows(PaymentFailedException.class, () -> service.handleWebhook(body, signatureOfAnotherBody));
        verifyNoInteractions(payments, jobs);
    }

    @Test
    void successfulPaymentCreatesThePrintJob() {
        Payment payment = pendingPayment();

        sendWebhook("charge.success");

        ArgumentCaptor<PrintJob> saved = ArgumentCaptor.forClass(PrintJob.class);
        verify(jobs).save(saved.capture());
        PrintJob job = saved.getValue();
        assertEquals(STUDENT, job.getUserId());
        assertEquals(3L, job.getFileId());
        assertEquals("PETG", job.getMaterial());
        assertEquals("HIGH", job.getQuality());
        assertEquals(2, job.getQuantity());
        assertEquals("20%", job.getInfill());
        assertEquals("COMPLETED", payment.getStatus());
        assertEquals(50L, payment.getPrintJobId());
        assertNotNull(payment.getCompletedAt());
    }

    @Test
    void repeatedWebhookCreatesOnlyOneJob() {
        pendingPayment();

        sendWebhook("charge.success");
        sendWebhook("charge.success");

        verify(jobs, times(1)).save(any());
    }

    @Test
    void paymentStaysPendingWhenPaystackDoesNotConfirmIt() {
        Payment payment = pendingPayment();
        doThrow(new PaymentFailedException("abandoned")).when(service).verifyWithPaystack(REFERENCE);

        assertThrows(PaymentFailedException.class, () -> sendWebhook("charge.success"));

        assertEquals("PENDING", payment.getStatus());
        verify(jobs, never()).save(any());
    }

    @Test
    void failedChargeMarksThePaymentFailed() {
        Payment payment = pendingPayment();

        sendWebhook("charge.failed");

        assertEquals("FAILED", payment.getStatus());
    }

    @Test
    void lateFailureDoesNotUndoACompletedPayment() {
        Payment payment = pendingPayment();
        payment.setStatus("COMPLETED");

        sendWebhook("charge.failed");

        assertEquals("COMPLETED", payment.getStatus());
    }

    @Test
    void unknownReferenceIsReported() {
        assertThrows(PaymentNotFoundException.class, () -> sendWebhook("charge.success"));
    }

    @Test
    void marketplaceSalePaysTheDesignerTheBasePriceMinusFifteenPercent() {
        pendingPayment().setListingId(4L);
        DesignListing listing = new DesignListing();
        listing.setFileId(8L);
        listing.setDesignerId(DESIGNER);
        listing.setBasePrice(new BigDecimal("20.00"));
        when(listings.findById(4L)).thenReturn(Optional.of(listing));
        User designer = userWithWallet(DESIGNER, "5.00");

        sendWebhook("charge.success");

        assertAmount("22.00", designer.getWalletBalance());
        assertAmount("22.00", designer.getTotalEarnings());
        assertAmount("17.00", listing.getTotalEarnings());
        assertEquals(1, listing.getTotalOrders());
    }

    @Test
    void designRequestPaysTheDesignerAndCreatesNoPrintJob() {
        Payment payment = pendingPayment();
        payment.setRequestId(6L);
        payment.setAmount(new BigDecimal("100.00"));
        DesignRequest request = new DesignRequest();
        request.setDesignerId(DESIGNER);
        when(requests.findById(6L)).thenReturn(Optional.of(request));
        User designer = userWithWallet(DESIGNER, "0.00");

        sendWebhook("charge.success");

        assertAmount("85.00", designer.getWalletBalance());
        verify(jobs, never()).save(any());
    }

    @Test
    void premiumUpgradeSetsTheFlagAndCreatesNoPrintJob() {
        pendingPayment().setIsPremiumUpgrade(true);
        User student = userWithWallet(STUDENT, "0.00");

        sendWebhook("charge.success");

        assertTrue(student.isPremium());
        verify(jobs, never()).save(any());
    }

    @Test
    void cannotPayForSomeoneElsesEstimate() {
        pendingPayment();

        assertThrows(AccessDeniedException.class, () -> service.initiatePayment(
                5L, null, null, 99L, "x@example.com", null, null, false));
    }

    @Test
    void cannotStartASecondPaymentForTheSameEstimate() {
        Payment existing = pendingPayment();
        when(payments.findByEstimateIdAndStatus(5L, "PENDING")).thenReturn(Optional.of(existing));

        assertThrows(DuplicatePaymentException.class, () -> service.initiatePayment(
                5L, null, null, STUDENT, "x@example.com", null, null, false));
    }

    @Test
    void cannotRetryACompletedPaymentOrSomeoneElses() {
        Payment payment = pendingPayment();
        assertThrows(PaymentFailedException.class, () -> service.retryPayment(1L, 99L, "x@example.com"));

        payment.setStatus("COMPLETED");
        assertThrows(PaymentFailedException.class, () -> service.retryPayment(1L, STUDENT, "x@example.com"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "10.01"})
    void invalidWithdrawalLeavesTheWalletAlone(String amount) {
        User designer = userWithWallet(DESIGNER, "10.00");

        assertThrows(PaymentFailedException.class, () -> service.requestWithdrawal(
                DESIGNER, new BigDecimal(amount), "MTN", "0000000000"));

        assertAmount("10.00", designer.getWalletBalance());
        verifyNoInteractions(withdrawals);
    }
}
