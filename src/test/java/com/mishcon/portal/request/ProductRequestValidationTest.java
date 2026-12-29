package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mishcon.portal.common.ApiException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProductRequestValidationTest {
    @Test
    void requiresAndTrimsConfluenceSpaceDetails() {
        RequestController.CreateRequest request = request("Create a Confluence space", "Create a space",
                Map.of("spaceName", " Product Docs ", "spaceDescription", " Engineering documentation "));

        assertEquals(Map.of("spaceName", "Product Docs", "spaceDescription", "Engineering documentation"),
                RequestService.productDetails(request, true));
    }

    @Test
    void rejectsIncompleteJiraProjectDetails() {
        RequestController.CreateRequest request = request("Create a Jira project", "Software project",
                Map.of("projectName", "Product Platform"));

        ApiException error = assertThrows(ApiException.class, () -> RequestService.productDetails(request, true));

        assertEquals("REQUEST_DETAILS_REQUIRED", error.code());
    }

    @Test
    void releaseWorkflowRequiresReleaseVersion() {
        RequestController.CreateRequest request = request("Run GitHub workflow", "Run a release workflow",
                Map.of("repository", "product-api", "workflowName", "release.yml",
                        "branch", "main", "environment", "production"));

        ApiException error = assertThrows(ApiException.class, () -> RequestService.productDetails(request, true));

        assertEquals("REQUEST_DETAILS_REQUIRED", error.code());
    }

    @Test
    void rejectsAMalformedJiraProjectKey() {
        RequestController.CreateRequest request = request("Create a Jira project", "Software project",
                Map.of("projectName", "Client Portal", "projectKey", "client portal", "projectDescription", "Work"));

        assertEquals("BAD_PROJECT_KEY", assertThrows(ApiException.class,
                () -> RequestService.productDetails(request, true)).code());
    }

    @Test
    void cardsAddedLaterAskForANameAndDescription() {
        Map<String, String> details = Map.of("resourceName", "Orders DB", "resourceDescription", "Reporting");

        assertEquals(details, RequestService.productDetails(request("Grant database access", "Read", details), true));
        assertEquals("REQUEST_DETAILS_REQUIRED", assertThrows(ApiException.class, () -> RequestService
                .productDetails(request("Grant database access", "Read", Map.of()), true)).code());
    }

    private static RequestController.CreateRequest request(String capability, String option,
                                                           Map<String, String> details) {
        return new RequestController.CreateRequest("app_engg_catalogue", capability, option, "Justification",
                "backup", true, 0, 0, null, null, null, null, null, null, null, null, details, "shraddha");
    }
}
