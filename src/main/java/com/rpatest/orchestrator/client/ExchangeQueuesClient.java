package com.rpatest.orchestrator.client;

import com.rpatest.orchestrator.dto.EnqueueExchangeQueueDto;
import com.rpatest.orchestrator.dto.ExchangeQueueCreateDto;
import com.rpatest.orchestrator.dto.ExchangeQueueDto;
import com.rpatest.orchestrator.dto.ExchangeQueueValueDto;
import com.rpatest.orchestrator.dto.ListResultDto;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class ExchangeQueuesClient implements ExchangeQueuesPort {

    private final RestClient restClient;

    public ExchangeQueuesClient(@Qualifier("orchestratorRestClient") RestClient restClient) {
        this.restClient = restClient;
    }

    @Override
    // Без @Retry: POST не идемпотентен — при повторе после потерянного ответа очередь
    // либо создастся дубликатом по имени (конфликт), либо шаг упадёт, хотя очередь уже есть.
    @CircuitBreaker(name = "orchestrator")
    public void create(ExchangeQueueCreateDto request) {
        OrchestratorClientSupport.execute("create exchange queue " + request.name(), () -> restClient.post()
                .uri("/api/ExchangeQueues")
                .body(request)
                .retrieve()
                .toBodilessEntity());
    }

    @Override
    @Retry(name = "orchestrator-read")
    @CircuitBreaker(name = "orchestrator")
    public List<ExchangeQueueDto> list() {
        return OrchestratorClientSupport.execute("list exchange queues", () -> restClient.get()
                .uri("/api/ExchangeQueues")
                .retrieve()
                .body(new ParameterizedTypeReference<List<ExchangeQueueDto>>() {
                }));
    }

    @Override
    public Optional<ExchangeQueueDto> findByName(String name) {
        return list().stream().filter(q -> name.equals(q.name())).findFirst();
    }

    @Override
    // Без @Retry: enqueue добавляет элемент — при повторе после потерянного ответа та же
    // транзакция добавится дважды (эндпоинт поддерживает idempotencyKey, но мы его не шлём).
    @CircuitBreaker(name = "orchestrator")
    public void enqueue(String queueName, EnqueueExchangeQueueDto item) {
        OrchestratorClientSupport.execute("enqueue item into " + queueName, () -> restClient.put()
                .uri("/api/ExchangeQueues/v2/enqueue/{queueName}", queueName)
                .body(item)
                .retrieve()
                .toBodilessEntity());
    }

    @Override
    @Retry(name = "orchestrator-read")
    @CircuitBreaker(name = "orchestrator")
    public ListResultDto<ExchangeQueueValueDto> listItems(UUID queueId, int pageNumber, int pageSize) {
        // /api/ExchangeQueues/{id}/Items (без версии) не актуален на реальном стенде — подтверждено
        // рабочим Python-клиентом (orc_worker.py), который читает список элементов только через v2
        // и распаковывает ответ по ключу "result" (форма ListResult, как у RpaProjectLaunches), а
        // не "items" (PageDto), которую ошибочно предполагали раньше.
        return OrchestratorClientSupport.execute("list items of queue " + queueId, () -> restClient.get()
                .uri(uriBuilder -> uriBuilder.path("/api/ExchangeQueues/v2/{id}/Items")
                        .queryParam("pageNumber", pageNumber)
                        .queryParam("pageSize", pageSize)
                        .build(queueId))
                .retrieve()
                .body(new ParameterizedTypeReference<ListResultDto<ExchangeQueueValueDto>>() {
                }));
    }

    @Override
    @Retry(name = "orchestrator-read")
    @CircuitBreaker(name = "orchestrator")
    public ListResultDto<ExchangeQueueValueDto> listItems(
            UUID queueId, int pageNumber, int pageSize, String naturalKey, boolean naturalKeyPart) {
        // NaturalKey/NaturalKeyPart — параметры фильтрации того же v2-эндпоинта на стороне
        // оркестратора (см. orc_swagger.json), не задокументированные ни в OrcService.java, ни в
        // orc_worker.py, но присутствующие в схеме — фильтрация по ним избавляет от постраничного
        // перебора всей (потенциально многотысячной) очереди ради поиска известных ключей.
        return OrchestratorClientSupport.execute("list items of queue " + queueId + " by naturalKey " + naturalKey,
                () -> restClient.get()
                        .uri(uriBuilder -> uriBuilder.path("/api/ExchangeQueues/v2/{id}/Items")
                                .queryParam("pageNumber", pageNumber)
                                .queryParam("pageSize", pageSize)
                                .queryParam("NaturalKey", naturalKey)
                                .queryParam("NaturalKeyPart", naturalKeyPart)
                                .build(queueId))
                        .retrieve()
                        .body(new ParameterizedTypeReference<ListResultDto<ExchangeQueueValueDto>>() {
                        }));
    }

    @Override
    @Retry(name = "orchestrator-write")
    @CircuitBreaker(name = "orchestrator")
    public void delete(UUID queueId) {
        OrchestratorClientSupport.execute("delete exchange queue " + queueId, () -> restClient.delete()
                .uri("/api/ExchangeQueues/{id}", queueId)
                .retrieve()
                .toBodilessEntity());
    }
}
