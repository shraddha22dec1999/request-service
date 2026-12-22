package com.mishcon.portal.request;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RequestRepository extends JpaRepository<AccessRequest, Long> {
    List<AccessRequest> findByRequesterOrderBySeqDesc(String requester);

    List<AccessRequest> findByStatusOrderBySeqDesc(AccessRequest.Status status);

    List<AccessRequest> findByRequesterAndCatalogueIdAndCapabilityAndOptionNameAndStatusIn(
            String requester, String catalogueId, String capability, String optionName, List<AccessRequest.Status> statuses);

    List<AccessRequest> findAllByOrderBySeqDesc();

    List<AccessRequest> findByRequesterAndCapabilityOrderBySeqDesc(String requester, String capability);

    List<AccessRequest> findByRequesterAndStatusOrderBySeqAsc(String requester, AccessRequest.Status status);

    List<AccessRequest> findByCapabilityInOrderBySeqDesc(List<String> capabilities);

    List<AccessRequest> findByParentRequestIdOrderBySeqAsc(String parentRequestId);

    List<AccessRequest> findByClosedByRequestIdOrderBySeqAsc(String closedByRequestId);
}
