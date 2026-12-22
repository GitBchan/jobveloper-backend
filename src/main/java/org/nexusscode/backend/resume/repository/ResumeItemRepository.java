package org.nexusscode.backend.resume.repository;

import org.nexusscode.backend.resume.domain.ResumeItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface ResumeItemRepository extends JpaRepository<ResumeItem, Long> {
    @Query("select i from ResumeItem i join fetch i.resume r join fetch r.application a join fetch a.user " +
            "where i.id = :id and r.user.id = :userId and a.user.id = :userId")
    Optional<ResumeItem> findOwnedWithApplication(Long id, Long userId);

    @Query("select ri from ResumeItem ri where ri.resume.id = :id order by ri.id")
    Optional<List<ResumeItem>> findByResumeId(Long id);
}
