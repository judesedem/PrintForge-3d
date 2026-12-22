package com.printforge.order.queueservice.service;

import com.printforge.order.estimateservice.model.Estimate;
import com.printforge.order.estimateservice.repository.EstimateRepository;
import com.printforge.order.fileservice.model.ModelFile;
import com.printforge.order.fileservice.repository.ModelFileRepository;
import com.printforge.order.labservice.model.LabLocation;
import com.printforge.order.labservice.service.LabLocationService;
import com.printforge.order.notificationservice.service.NotificationService;
import com.printforge.order.printerservice.exception.PrinterBusyException;
import com.printforge.order.printerservice.model.Printer;
import com.printforge.order.printerservice.repository.PrinterRepository;
import com.printforge.order.queueservice.exception.InvalidJobStatusException;
import com.printforge.order.queueservice.model.PrintJob;
import com.printforge.order.queueservice.repository.PrintJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PrintQueueServiceTest {

    private static final long JOB_ID = 1L;
    private static final long STUDENT = 7L;
    private static final long SOMEONE_ELSE = 8L;

    private PrintJobRepository jobs;
    private ModelFileRepository files;
    private EstimateRepository estimates;
    private PrinterRepository printers;
    private NotificationService notifications;
    private LabLocationService labs;
    private PrintQueueService service;

    @BeforeEach
    void setUp() {
        jobs = mock(PrintJobRepository.class);
        files = mock(ModelFileRepository.class);
        estimates = mock(EstimateRepository.class);
        printers = mock(PrinterRepository.class);
        notifications = mock(NotificationService.class);
        labs = mock(LabLocationService.class);
        service = new PrintQueueService(jobs, files, estimates, printers, notifications, labs);
        when(jobs.save(any(PrintJob.class))).thenAnswer(call -> call.getArgument(0));
    }

    private PrintJob jobWithStatus(String status) {
        PrintJob job = new PrintJob();
        job.setId(JOB_ID);
        job.setUserId(STUDENT);
        job.setStatus(status);
        when(jobs.findById(JOB_ID)).thenReturn(Optional.of(job));
        return job;
    }

    private Printer printer(String name, String status) {
        Printer printer = new Printer();
        printer.setPrinterName(name);
        printer.setStatus(status);
        when(printers.findByPrinterName(name)).thenReturn(Optional.of(printer));
        return printer;
    }

    private void fileAndEstimateOwnedBy(long fileOwner, long estimateOwner) {
        ModelFile file = new ModelFile();
        file.setUserId(fileOwner);
        when(files.findById(1L)).thenReturn(Optional.of(file));
        Estimate estimate = new Estimate();
        estimate.setUserId(estimateOwner);
        when(estimates.findById(2L)).thenReturn(Optional.of(estimate));
    }

    @ParameterizedTest
    @CsvSource({"APPROVED, PRINTING", "PRINTING, READY", "READY, COLLECTED"})
    void allowsEachLifecycleStep(String from, String to) {
        jobWithStatus(from);

        assertEquals(to, service.transitionJobStatus(JOB_ID, to).getStatus());
    }

    @ParameterizedTest
    @CsvSource({"SUBMITTED, PRINTING", "APPROVED, READY", "APPROVED, COLLECTED",
            "PRINTING, COLLECTED", "READY, PRINTING", "COLLECTED, READY", "PRINTING, REJECTED"})
    void rejectsSkippedBackwardAndUnknownSteps(String from, String to) {
        PrintJob job = jobWithStatus(from);

        assertThrows(InvalidJobStatusException.class, () -> service.transitionJobStatus(JOB_ID, to));
        assertEquals(from, job.getStatus());
        verify(jobs, never()).save(any());
    }

    @Test
    void readyNotificationNamesTheLab() {
        jobWithStatus("PRINTING").setLabLocationId(3L);
        LabLocation lab = new LabLocation();
        lab.setName("Main Lab");
        lab.setAddress("Block A");
        when(labs.findById(3L)).thenReturn(Optional.of(lab));

        service.transitionJobStatus(JOB_ID, "READY");

        verify(notifications).createNotification(eq(STUDENT), eq("Ready for Pickup"),
                contains("Main Lab, Block A"), eq("success"), eq("printforge://jobs/1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"READY", "COLLECTED", "FINISHED"})
    void generalUpdateCannotSetPickupOrUnknownStatuses(String status) {
        jobWithStatus("PRINTING");

        assertThrows(InvalidJobStatusException.class,
                () -> service.updateJobStatus(JOB_ID, status, null, null, null));
        verify(jobs, never()).save(any());
    }

    @Test
    void reassigningAJobSwapsThePrinters() {
        PrintJob job = jobWithStatus("QUEUED");
        job.setAssignedPrinter("Old");
        Printer oldPrinter = printer("Old", "BUSY");
        Printer newPrinter = printer("New", "AVAILABLE");

        service.updateJobStatus(JOB_ID, "PRINTING", "New", null, null);

        assertEquals("New", job.getAssignedPrinter());
        assertEquals("AVAILABLE", oldPrinter.getStatus());
        assertEquals("BUSY", newPrinter.getStatus());
        assertNotNull(job.getStartedAt());
    }

    @Test
    void busyPrinterCannotBeAssigned() {
        jobWithStatus("QUEUED");
        printer("Taken", "BUSY");

        assertThrows(PrinterBusyException.class,
                () -> service.updateJobStatus(JOB_ID, "PRINTING", "Taken", null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "REJECTED"})
    void finishingAJobFreesItsPrinter(String status) {
        PrintJob job = jobWithStatus("PRINTING");
        job.setAssignedPrinter("Printer-A");
        Printer printer = printer("Printer-A", "BUSY");

        service.updateJobStatus(JOB_ID, status, null, null, null);

        assertEquals("AVAILABLE", printer.getStatus());
        assertNotNull(job.getCompletedAt());
    }

    @Test
    void createsAJobFromYourOwnFileAndEstimate() {
        fileAndEstimateOwnedBy(STUDENT, STUDENT);

        assertEquals(STUDENT, service.createPrintJob(1L, 2L, STUDENT).getUserId());
    }

    @Test
    void cannotUseSomeoneElsesFileOrEstimate() {
        fileAndEstimateOwnedBy(SOMEONE_ELSE, STUDENT);
        assertThrows(AccessDeniedException.class, () -> service.createPrintJob(1L, 2L, STUDENT));

        fileAndEstimateOwnedBy(STUDENT, SOMEONE_ELSE);
        assertThrows(AccessDeniedException.class, () -> service.createPrintJob(1L, 2L, STUDENT));
        verify(jobs, never()).save(any());
    }
}
