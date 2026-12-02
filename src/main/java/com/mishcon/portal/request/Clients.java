package com.mishcon.portal.request;

import com.mishcon.portal.common.BffClient;
import java.util.List;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Calls to the catalogue, provisioning and audit services. All of them go through the BFF. */
@Component
class Clients {
    private final RestClient bff;

    Clients(BffClient bff) {
        this.bff = bff.http();
    }

    record CatalogueView(String id, String name, String l1, String l2) {}

    record CapabilityView(String name, String risk, List<String> options) {}

    record CatalogueDetail(CatalogueView catalogue, List<CapabilityView> capabilities) {}

    record JobView(long id, String status, String message) {}

    CatalogueDetail catalogue(String id) {
        return bff.get().uri("/api/v1/catalogues/internal/{id}", id).retrieve().body(CatalogueDetail.class);
    }

    JobView provision(Map<String, Object> grant) {
        return bff.post().uri("/internal/provisioning/jobs").body(grant).retrieve().body(JobView.class);
    }

    List<Map<String, Object>> activity(String requestId) {
        return bff.get().uri("/internal/audit?requestId={r}", requestId).retrieve()
                .body(new ParameterizedTypeReference<List<Map<String, Object>>>() {});
    }
}
