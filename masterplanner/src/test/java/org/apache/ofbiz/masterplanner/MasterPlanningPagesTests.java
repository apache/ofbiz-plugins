/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 *******************************************************************************/
package org.apache.ofbiz.masterplanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;

import org.junit.jupiter.api.Test;

/** Which screen a page another plugin adds to Master Planning draws: only one the settings name, of a component. */
public class MasterPlanningPagesTests {

    @Test
    public void aSettingNamesTheScreenByItsLocationAndName() {
        assertEquals(Map.of("location", "component://example/widget/ExampleScreens.xml", "name", "Example"),
                MasterPlanningPages.parse("component://example/widget/ExampleScreens.xml#Example"));
    }

    @Test
    public void noSettingDrawsNothing() {
        assertNull(MasterPlanningPages.parse(""));
        assertNull(MasterPlanningPages.parse(null));
    }

    @Test
    public void onlyAComponentsScreenIsDrawn() {
        assertNull(MasterPlanningPages.parse("file:///tmp/Screens.xml#Example"), "not a component's");
        assertNull(MasterPlanningPages.parse("component://example/widget/ExampleScreens.xml"), "no screen name");
        assertNull(MasterPlanningPages.parse("component://example/widget/ExampleScreens.xml#"), "an empty screen name");
    }

    @Test
    public void aKeyIsLettersAndDigitsOnly() {
        assertNull(MasterPlanningPages.screenOf(null, "../Example"), "checked before any setting is read");
        assertNull(MasterPlanningPages.screenOf(null, "Example.location"));
        assertNull(MasterPlanningPages.screenOf(null, ""));
        assertNull(MasterPlanningPages.screenOf(null, null));
    }
}
