package com.mishcon.portal.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DemoRequestDataTest {
    @Mock RequestRepository repo;

    @Test
    void seedsTheThreePreviousRequestStatusesWhenEmpty() {
        List<AccessRequest> saved = new ArrayList<>();
        when(repo.count()).thenReturn(0L);
        when(repo.saveAll(org.mockito.ArgumentMatchers.<AccessRequest>anyList())).thenAnswer(invocation -> {
            for (Object request : (Iterable<?>) invocation.getArgument(0)) {
                saved.add((AccessRequest) request);
            }
            return saved;
        });

        new DemoRequestData(repo).run();

        assertEquals(3, saved.size());
        assertEquals(List.of(AccessRequest.Status.REJECTED, AccessRequest.Status.ACTIVE, AccessRequest.Status.ACTIVE),
                saved.stream().map(request -> request.status).toList());
        assertEquals("shraddha", saved.get(0).requester);
        assertEquals("amit", saved.get(0).steps.get(1).decidedBy);
        assertEquals(saved.get(1).decidedAt.atZone(ZoneOffset.UTC).plusMonths(6).toInstant(),
                saved.get(1).expiresAt);
        verify(repo).saveAll(anyList());
    }

    @Test
    void doesNotSeedOverExistingRequests() {
        when(repo.count()).thenReturn(1L);

        new DemoRequestData(repo).run();

        verify(repo, org.mockito.Mockito.never()).saveAll(org.mockito.ArgumentMatchers.<AccessRequest>anyList());
    }
}
