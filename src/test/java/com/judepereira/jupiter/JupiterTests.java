package com.judepereira.jupiter;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.judepereira.jupiter.agent.catalog.ModelCatalogService;
import com.judepereira.jupiter.testsupport.ModelCatalogTestSupport;
import com.judepereira.jupiter.testsupport.TestEncryptionConfiguration;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@Import({JupiterTests.TestCatalogConfiguration.class, TestEncryptionConfiguration.class})
class JupiterTests {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void contextLoads() throws Exception {
        var response = mockMvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse();
        String html = response.getContentAsString();

        String cssPath = "/webjars/bootstrap/5.3.2/dist/css/bootstrap.min.css";
        String jsPath = "/webjars/bootstrap/5.3.2/dist/js/bootstrap.bundle.min.js";
        Assertions.assertTrue(html.contains(cssPath));
        Assertions.assertTrue(html.contains(jsPath));
        mockMvc.perform(get(cssPath)).andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("Bootstrap")));
        mockMvc.perform(get(jsPath)).andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("Bootstrap")));
    }

    @TestConfiguration
    static class TestCatalogConfiguration {

        @Bean(name = "modelCatalogService")
        ModelCatalogService modelCatalogService() {
            ModelCatalogService delegate = ModelCatalogTestSupport.modelCatalogService();
            ModelCatalogService fake = Mockito.mock(ModelCatalogService.class);
            when(fake.list()).thenReturn(delegate.list());
            when(fake.defaultModelId()).thenReturn(delegate.defaultModelId());
            when(fake.getRequired(any())).thenAnswer(invocation -> delegate.getRequired(invocation.getArgument(0)));
            when(fake.hasProviderModel(any()))
                    .thenAnswer(invocation -> delegate.hasProviderModel(invocation.getArgument(0)));
            when(fake.resolveOrDefault(any()))
                    .thenAnswer(invocation -> delegate.resolveOrDefault(invocation.getArgument(0)));
            return fake;
        }
    }
}
