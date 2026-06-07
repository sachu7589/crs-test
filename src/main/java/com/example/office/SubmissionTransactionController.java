package com.example.office;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/submission-transactions")
public class SubmissionTransactionController {

    private final DhpoSubmissionService service;
    private final SubmissionTransactionRepository repository;

    public SubmissionTransactionController(DhpoSubmissionService service,
            SubmissionTransactionRepository repository) {
        this.service = service;
        this.repository = repository;
    }

    /**
     * Triggers a fetch across all offices for the given date window.
     *
     * dates: dd/MM/yyyy HH:mm (eClaimLink format), e.g. 01/01/2026 00:00
     */
    @PostMapping("/fetch")
    public DhpoSubmissionService.FetchSummary fetch(
            @RequestParam String fromDate,
            @RequestParam String toDate) {
        return service.fetchAll(fromDate, toDate);
    }

    @GetMapping
    public List<SubmissionTransaction> all() {
        return repository.findAll();
    }

    @GetMapping("/office/{officeId}")
    public List<SubmissionTransaction> byOffice(@org.springframework.web.bind.annotation.PathVariable Long officeId) {
        return repository.findByOfficeId(officeId);
    }
}
