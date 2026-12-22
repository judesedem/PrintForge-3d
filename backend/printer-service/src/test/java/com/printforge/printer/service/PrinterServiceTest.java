package com.printforge.printer.service;

import com.printforge.printer.exception.DuplicatePrinterException;
import com.printforge.printer.exception.InvalidPrinterStatusException;
import com.printforge.printer.exception.PrinterNotFoundException;
import com.printforge.printer.model.Printer;
import com.printforge.printer.repository.PrinterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PrinterServiceTest {

    private PrinterRepository repository;
    private PrinterService service;

    @BeforeEach
    void setUp() {
        repository = mock(PrinterRepository.class);
        service = new PrinterService(repository);
        when(repository.save(any(Printer.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void newPrinterStartsAvailable() {
        Printer printer = service.registerPrinter("Printer-A", "Lab 1");

        assertEquals("Printer-A", printer.getPrinterName());
        assertEquals("Lab 1", printer.getLabLocation());
        assertEquals("AVAILABLE", printer.getStatus());
    }

    @Test
    void duplicateNameIsRejected() {
        when(repository.existsByPrinterName("Printer-A")).thenReturn(true);

        assertThrows(DuplicatePrinterException.class, () -> service.registerPrinter("Printer-A", "Lab 1"));
        verify(repository, never()).save(any());
    }

    @Test
    void statusIsNormalised() {
        when(repository.findById(1L)).thenReturn(Optional.of(new Printer()));

        assertEquals("MAINTENANCE", service.updatePrinterStatus(1L, " maintenance ").getStatus());
    }

    @Test
    void unknownStatusIsRejected() {
        when(repository.findById(1L)).thenReturn(Optional.of(new Printer()));

        assertThrows(InvalidPrinterStatusException.class, () -> service.updatePrinterStatus(1L, "BROKEN"));
        assertThrows(InvalidPrinterStatusException.class, () -> service.updatePrinterStatus(1L, null));
        verify(repository, never()).save(any());
    }

    @Test
    void deletingAMissingPrinterFails() {
        assertThrows(PrinterNotFoundException.class, () -> service.deletePrinter(404L));
        verify(repository, never()).deleteById(any());
    }
}
