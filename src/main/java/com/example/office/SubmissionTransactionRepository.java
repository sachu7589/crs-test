package com.example.office;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SubmissionTransactionRepository extends JpaRepository<SubmissionTransaction, Long> {

    boolean existsByOfficeIdAndFileId(Long officeId, String fileId);

    List<SubmissionTransaction> findByOfficeId(Long officeId);
}
