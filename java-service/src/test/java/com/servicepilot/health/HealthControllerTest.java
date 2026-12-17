package com.servicepilot.health;

import com.servicepilot.warranty.WarrantySecurityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(HealthController.class)
@Import(WarrantySecurityConfiguration.class)
class HealthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void returnsUpHealthStatus() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"status\":\"UP\"}", JsonCompareMode.STRICT));
    }

    @Test
    void preservesMissingPublicRouteAndDeniesUnconfiguredBusinessRoute() throws Exception {
        mockMvc.perform(get("/health-typo")).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/orders/SP2025120901/items/4201/warranty"))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectsMutationOnHealthEndpoint() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/health"))
                .andExpect(status().isForbidden());
        org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new HealthController()).build()
                .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/health"))
                .andExpect(status().isMethodNotAllowed());
    }

}
