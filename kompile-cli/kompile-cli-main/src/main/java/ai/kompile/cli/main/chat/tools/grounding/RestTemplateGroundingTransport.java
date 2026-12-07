/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Spring {@link RestTemplate} transport bridge used strictly by unit tests that inject a
 * {@code MockRestServiceServer}-backed {@code RestTemplate} into {@link GroundingBackendClient}.
 *
 * <p>Kept in its own class so production {@code kompile-cli-harness} execution never loads any
 * Spring Web classes.</p>
 */
final class RestTemplateGroundingTransport implements GroundingBackendClient.Transport {

    private final RestTemplate restTemplate;

    RestTemplateGroundingTransport(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    @Override
    public GroundingBackendClient.GroundingResponse postJson(String url, String jsonBody, Duration readTimeout) {
        return exchange(HttpMethod.POST, url, jsonEntity(jsonBody));
    }

    @Override
    public GroundingBackendClient.GroundingResponse putJson(String url, String jsonBody, Duration readTimeout) {
        return exchange(HttpMethod.PUT, url, jsonEntity(jsonBody));
    }

    @Override
    public GroundingBackendClient.GroundingResponse postMultipartFile(
            String url, Path file, Long factSheetId, boolean requireManaged) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new FileSystemResource(file));
        if (factSheetId != null) {
            body.add("factSheetId", factSheetId.toString());
        }
        if (requireManaged) {
            body.add("requireManaged", "true");
        }
        return exchange(HttpMethod.POST, url, new HttpEntity<>(body, headers));
    }

    @Override
    public GroundingBackendClient.GroundingResponse getJson(String url, Duration readTimeout) {
        return exchange(HttpMethod.GET, url, acceptJson());
    }

    @Override
    public GroundingBackendClient.GroundingResponse deleteJson(String url) {
        return exchange(HttpMethod.DELETE, url, acceptJson());
    }

    @Override
    public GroundingBackendClient.BinaryResponse getBytes(String url) {
        try {
            ResponseEntity<byte[]> resp = restTemplate.getForEntity(url, byte[].class);
            return new GroundingBackendClient.BinaryResponse(resp.getStatusCode().value(),
                    resp.getBody() != null ? resp.getBody() : new byte[0]);
        } catch (RestClientResponseException e) {
            return new GroundingBackendClient.BinaryResponse(
                    e.getStatusCode().value(), e.getResponseBodyAsByteArray());
        } catch (ResourceAccessException e) {
            throw new GroundingBackendClient.TransportException(e.getMessage(), e);
        }
    }

    private GroundingBackendClient.GroundingResponse exchange(
            HttpMethod method, String url, HttpEntity<?> entity) {
        try {
            ResponseEntity<String> resp = restTemplate.exchange(url, method, entity, String.class);
            return new GroundingBackendClient.GroundingResponse(resp.getStatusCode().value(),
                    resp.getBody() != null ? resp.getBody() : "");
        } catch (RestClientResponseException e) {
            return new GroundingBackendClient.GroundingResponse(e.getStatusCode().value(),
                    e.getResponseBodyAsString(StandardCharsets.UTF_8));
        } catch (ResourceAccessException e) {
            throw new GroundingBackendClient.TransportException(e.getMessage(), e);
        }
    }

    private static HttpEntity<Void> acceptJson() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return new HttpEntity<>(headers);
    }

    private static HttpEntity<String> jsonEntity(String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return new HttpEntity<>(jsonBody, headers);
    }
}
