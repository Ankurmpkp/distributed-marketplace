package dev.ankur.marketplace.payment;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(PaymentController.class)
@TestPropertySource(properties = {"payment.latency-ms=0", "payment.decline-above-cents=5000"})
class PaymentControllerTest {

    @Autowired
    MockMvc mvc;

    @org.junit.jupiter.api.BeforeEach
    void resetFaults() throws Exception {
        mvc.perform(put("/admin/faults").contentType(MediaType.APPLICATION_JSON)
                .content("{\"latencyMs\":0,\"failureRate\":0,\"down\":false}"));
    }

    @Test
    void chargeIsIdempotentPerOrder() throws Exception {
        String body = "{\"orderId\":\"o-1\",\"amountCents\":1200}";
        String first = mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CAPTURED"))
                .andReturn().getResponse().getContentAsString();
        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(content().json(first));
    }

    @Test
    void largeAmountsAreDeclined() throws Exception {
        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"o-2\",\"amountCents\":9000}"))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.status").value("DECLINED"));
    }

    @Test
    void voidBeforeChargeBlocksLateCharge() throws Exception {
        mvc.perform(post("/payments/o-3/void")).andExpect(jsonPath("$.status").value("VOIDED"));
        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"o-3\",\"amountCents\":100}"))
                .andExpect(jsonPath("$.status").value("VOIDED"));
    }

    @Test
    void downModeFailsFast() throws Exception {
        mvc.perform(put("/admin/faults").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"latencyMs\":0,\"failureRate\":0,\"down\":true}"))
                .andExpect(status().isOk());
        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"o-4\",\"amountCents\":100}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void rejectsInvalidRequest() throws Exception {
        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"\",\"amountCents\":0}"))
                .andExpect(status().isBadRequest());
    }
}
