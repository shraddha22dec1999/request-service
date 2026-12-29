package com.mishcon.portal.request;

import com.mishcon.portal.common.ApiException;
import com.mishcon.portal.common.BffClient;
import com.mishcon.portal.common.GlobalExceptionHandler;
import java.util.List;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Reads from the catalogue and audit services, through the BFF. Provisioning is asked through Kafka. */
@Component
class Clients {
    private final RestClient bff;

    Clients(BffClient bff) {
        this.bff = bff.http();
    }

    record CatalogueView(String id, String name, String l1, String l2) {}

    record CapabilityView(String name, String risk, List<String> options) {}

    record IntegrationLinks(String cmdbCiId, String cmdbUrl, String freshserviceServiceItemId, String freshserviceUrl) {}

    record CatalogueDetail(CatalogueView catalogue, List<CapabilityView> capabilities, IntegrationLinks integrationLinks) {}
    record GroupOwnerView(String owner) {}

    CatalogueDetail catalogue(String id) {
        return bff.get().uri("/api/v1/catalogues/internal/{id}", id).retrieve().body(CatalogueDetail.class);
    }

    GroupOwnerView groupOwner(String name) {
        return bff.get().uri("/api/v1/provisioning/directory/internal/groups/{name}/owner", name)
                .retrieve().body(GroupOwnerView.class);
    }

    GroupOwnerView ensureProductGroup(String name) {
        return bff.post().uri("/api/v1/provisioning/directory/internal/groups/ensure")
                .body(Map.of("name", name))
                .retrieve().body(GroupOwnerView.class);
    }

    /** Can this Cloud request be carried out? A refusal comes back as provisioning-service words it. */
    void checkCloud(String capability, String option, String person, Map<String, String> details) {
        try {
            bff.post().uri("/api/v1/provisioning/cloud/internal/check")
                    .body(Map.of("capability", capability, "option", option, "person", person, "details", details))
                    .retrieve().toBodilessEntity();
        } catch (HttpClientErrorException e) {
            GlobalExceptionHandler.ApiError error = null;
            try {
                error = e.getResponseBodyAs(GlobalExceptionHandler.ApiError.class);
            } catch (RestClientException unreadable) {
                // Not one of our errors.
            }
            HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
            if (error == null || error.code() == null || status == null) throw e;
            throw new ApiException(status, error.code(), error.message());
        }
    }

    List<Map<String, Object>> activity(String requestId) {
        return bff.get().uri("/internal/audit?requestId={r}", requestId).retrieve()
                .body(new ParameterizedTypeReference<List<Map<String, Object>>>() {});
    }
}
