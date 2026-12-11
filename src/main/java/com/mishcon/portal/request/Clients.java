package com.mishcon.portal.request;

import com.mishcon.portal.common.BffClient;
import java.util.List;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Reads from the catalogue and audit services, through the BFF. Provisioning is asked through Kafka. */
@Component
class Clients {
    private final RestClient bff;

    Clients(BffClient bff) {
        this.bff = bff.http();
    }

    record CatalogueView(String id, String name, String l1, String l2) {}

    record CapabilityView(String name, String risk, List<String> options) {}

    record CatalogueDetail(CatalogueView catalogue, List<CapabilityView> capabilities) {}

    CatalogueDetail catalogue(String id) {
        return bff.get().uri("/api/v1/catalogues/internal/{id}", id).retrieve().body(CatalogueDetail.class);
    }

    List<Map<String, Object>> activity(String requestId) {
        return bff.get().uri("/internal/audit?requestId={r}", requestId).retrieve()
                .body(new ParameterizedTypeReference<List<Map<String, Object>>>() {});
    }
}
