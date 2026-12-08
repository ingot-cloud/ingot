package com.ingot.perf.fixture;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.auth.api.config.BffAuthorityErrorDecoder;
import com.ingot.cloud.auth.api.rpc.RemoteBffLedgerService;
import com.ingot.cloud.bff.config.BffProperties;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.cloud.bff.service.LoginTransactionService;
import com.ingot.framework.commons.model.bff.AuthBinding;
import com.ingot.framework.commons.model.bff.BffLedgerCommand;
import com.ingot.framework.commons.model.bff.BffLedgerResult;
import com.ingot.framework.commons.model.support.R;
import feign.Client;
import feign.Feign;
import feign.Headers;
import feign.RequestLine;
import feign.Retryer;
import feign.codec.EncodeException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;

import static com.ingot.perf.fixture.ProbeServer.check;

/** Exercises the packaged BFF adapter through a loopback Feign transport. */
public final class BffProbe {
    interface ProbeTransport {
        @RequestLine("POST " + ProbeServer.BFF)
        @Headers("Content-Type: application/json")
        R<BffLedgerResult> execute(BffLedgerCommand command);
    }

    public static void main(String[] args) throws Exception {
        try (var server = new ProbeServer()) {
            var mapper = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
            var client = Feign.builder().client(new Client.Default(null, null)).retryer(Retryer.NEVER_RETRY)
                    .encoder((value, type, template) -> {
                        try {
                            template.body(mapper.writeValueAsBytes(value), StandardCharsets.UTF_8);
                        } catch (JsonProcessingException failure) {
                            throw new EncodeException("Unable to encode test command", failure);
                        }
                    })
                    .decoder((response, type) -> {
                        try (var stream = response.body().asInputStream()) {
                            return mapper.readValue(stream, mapper.getTypeFactory().constructType(type));
                        }
                    })
                    .errorDecoder(new BffAuthorityErrorDecoder())
                    .target(ProbeTransport.class, server.baseUri().toString());
            RemoteBffLedgerService transport = client::execute;
            var bff = new LoginTransactionService(transport, new BffProperties(), Clock.systemUTC());
            var binding = new AuthBinding();
            binding.setAppId("fixture-bff-app");
            binding.setBindingId("observer-test-binding");
            check(bff.createBinding(binding), "BFF adapter result changed");
            server.reply(503);
            try {
                bff.createBinding(binding);
                throw new AssertionError("expected BFF failure");
            } catch (BffAuthException expected) {
                // The adapter keeps its failure contract.
            }
            check(server.requests() == 2, "unexpected BFF transport request count");
        }
        System.out.println("BFF probe: HTTP adapter behavior verified");
    }
}
