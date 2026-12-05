package io.spendguard;

/** Deterministic domain event envelope ready for Kafka topic partitioning by cardId. */
public record CardSpendEvent(
        String topic,
        String partitionKey,
        String idempotencyKey,
        String payloadSha256,
        String currency,
        long amountMinor,
        boolean approved,
        String reasonCode) {

    public String toKafkaJson() {
        return "{"
                + "\"topic\":" + MiniJson.quote(topic)
                + ",\"partitionKey\":" + MiniJson.quote(partitionKey)
                + ",\"idempotencyKey\":" + MiniJson.quote(idempotencyKey)
                + ",\"payloadSha256\":" + MiniJson.quote(payloadSha256)
                + ",\"currency\":" + MiniJson.quote(currency)
                + ",\"amountMinor\":" + amountMinor
                + ",\"approved\":" + approved
                + ",\"reasonCode\":" + MiniJson.quote(reasonCode)
                + "}";
    }
}
