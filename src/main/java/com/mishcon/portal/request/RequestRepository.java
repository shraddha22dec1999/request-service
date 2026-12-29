package com.mishcon.portal.request;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RequestRepository extends JpaRepository<AccessRequest, Long> {
    List<AccessRequest> findByRequesterOrderBySeqDesc(String requester);

    List<AccessRequest> findByStatusOrderBySeqDesc(AccessRequest.Status status);

    List<AccessRequest> findByRequesterAndCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
            String requester, String catalogueId, String capability, String optionName, List<AccessRequest.Status> statuses);

    List<AccessRequest> findByCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
            String catalogueId, String capability, String optionName, List<AccessRequest.Status> statuses);

    List<AccessRequest> findByCatalogueIdAndStatusIn(String catalogueId, List<AccessRequest.Status> statuses);

    List<AccessRequest> findAllByOrderBySeqDesc();
}
