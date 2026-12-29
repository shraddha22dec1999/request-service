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

    record IntegrationLinks(String cmdbCiId, String cmdbUrl, String freshserviceServiceItemId, String freshserviceUrl) {}

    record CatalogueDetail(CatalogueView catalogue, List<CapabilityView> capabilities, IntegrationLinks integrationLinks) {}
    record GroupOwnerView(String owner) {}

    CatalogueDetail catalogue(String id) {
        return bff.get().uri("/api/v1/catalogues/internal/{id}", id).retrieve().body(CatalogueDetail.class);
    }

    record PortalKtView(boolean completed) {}

    /** Has this person confirmed that they read the portal KT document? */
    boolean portalKtConfirmed(String user) {
        PortalKtView kt = bff.get().uri("/api/v1/provisioning/portal-kt/internal/{user}", user)
                .retrieve().body(PortalKtView.class);
        return kt != null && kt.completed();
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

    List<Map<String, Object>> activity(String requestId) {
        return bff.get().uri("/internal/audit?requestId={r}", requestId).retrieve()
                .body(new ParameterizedTypeReference<List<Map<String, Object>>>() {});
    }
}
