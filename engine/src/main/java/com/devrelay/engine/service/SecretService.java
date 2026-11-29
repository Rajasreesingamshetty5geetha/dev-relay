package com.devrelay.engine.service;

import com.devrelay.engine.dto.SecretView;
import com.devrelay.engine.exception.ApiException;
import com.devrelay.engine.repository.WorkflowRepository;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class SecretService {

    private static final Logger log = LoggerFactory.getLogger(SecretService.class);

    private final WorkflowRepository repo;
    private final CryptoService crypto;

    public SecretService(WorkflowRepository repo, CryptoService crypto) {
        this.repo = repo;
        this.crypto = crypto;
    }

    public Mono<SecretView> put(String name, String value) {
        return Mono.fromCallable(() -> crypto.encrypt(value))
                .flatMap(encrypted -> repo.upsertSecret(name, encrypted))
                .doOnNext(s -> log.info("Secret {} stored", name));
    }

    public Flux<SecretView> list() {
        return repo.listSecrets();
    }

    public Mono<Void> delete(String name) {
        return repo.deleteSecret(name)
                .flatMap(n -> n == 0 ? Mono.<Void>error(ApiException.notFound("Secret " + name + " not found")) : Mono.empty())
                .then();
    }

    /** Decrypted values for the given names; unknown names are simply absent. */
    public Mono<Map<String, String>> resolve(Set<String> names) {
        if (names.isEmpty()) {
            return Mono.just(Map.of());
        }
        return repo.findSecrets(names).collectMap(WorkflowRepository.SecretRow::name, s -> crypto.decrypt(s.value()));
    }
}
