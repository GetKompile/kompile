/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessInstanceRegistrarTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsTwoWebHarnessInstancesSharingSameKompileHomeAndCleansUpOnShutdown() throws Exception {
        HarnessInstanceRegistrar first = new HarnessInstanceRegistrar();
        HarnessInstanceRegistrar second = new HarnessInstanceRegistrar();

        List<InstanceInfo> afterFirst = first.registerForPort(8081, "chat-harness", tempDir);
        assertEquals(1, afterFirst.size());

        List<InstanceInfo> afterSecond = second.registerForPort(8082, "chat-harness", tempDir);
        assertEquals(2, afterSecond.size(), "Both web harness instances on the same Kompile home must be visible");
        assertEquals(afterSecond.get(0).getHomeId(), afterSecond.get(1).getHomeId());

        second.onShutdown();
        List<InstanceInfo> afterStopSecond = InstanceRegistry.listLiveWebInstances(tempDir);
        assertEquals(1, afterStopSecond.size());
        assertEquals(8081, afterStopSecond.get(0).getPort());

        first.onShutdown();
        assertTrue(InstanceRegistry.listLiveWebInstances(tempDir).isEmpty());
    }
}
