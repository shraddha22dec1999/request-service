package com.mishcon.portal.request;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.events.ProvisioningCompleted;
import com.mishcon.portal.common.events.Topics;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Moves a request out of PROVISIONING when provisioning-service reports how the job ended. */
@Component
class ProvisioningResultListener {
    private final RequestService service;
    private final ObjectMapper json;

    ProvisioningResultListener(RequestService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @KafkaListener(topics = Topics.PROVISIONING_COMPLETED)
    void on(String payload) throws JsonProcessingException {
        service.onProvisioningCompleted(json.readValue(payload, ProvisioningCompleted.class));
    }
}
