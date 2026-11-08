package com.sawt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class SawtApiApplicationTests {

    @Test
    void applicationSanityCheck() {
        SawtApiApplication app = new SawtApiApplication();
        assertNotNull(app);
    }
}
