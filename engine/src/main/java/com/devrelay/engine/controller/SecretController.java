package com.devrelay.engine.controller;

import com.devrelay.engine.dto.SecretRequest;
import com.devrelay.engine.dto.SecretView;
import com.devrelay.engine.service.SecretService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api/secrets")
public class SecretController {

    private final SecretService secrets;

    public SecretController(SecretService secrets) {
        this.secrets = secrets;
    }

    @PostMapping
    public Mono<ResponseEntity<SecretView>> put(@Valid @RequestBody SecretRequest request) {
        return secrets.put(request.name(), request.value())
                .map(view -> ResponseEntity.status(HttpStatus.CREATED).body(view));
    }

    @GetMapping
    public Flux<SecretView> list() {
        return secrets.list();
    }

    @DeleteMapping("/{name}")
    public Mono<ResponseEntity<Void>> delete(@PathVariable String name) {
        return secrets.delete(name).thenReturn(ResponseEntity.noContent().<Void>build());
    }
}
