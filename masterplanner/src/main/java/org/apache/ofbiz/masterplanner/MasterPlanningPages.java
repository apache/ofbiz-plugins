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

import java.util.Map;
import java.util.regex.Pattern;

import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.Delegator;
import org.apache.ofbiz.entity.util.EntityUtilProperties;

/**
 * The pages another plugin adds to Master Planning, drawn within this app by the request MasterPlanningPage: each is
 * the screen that masterplanner.properties, or a SystemProperty over it, names as {@code masterplanning.page.<key>}.
 * A request names a page by its key only, so it can draw no screen the settings do not name.
 */
public final class MasterPlanningPages {

    private static final String RESOURCE = "masterplanner";
    private static final String PREFIX = "masterplanning.page.";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9]+");
    private static final String COMPONENT = "component://";

    private MasterPlanningPages() {
    }

    /**
     * The screen of the page a key names, as its {@code location} and {@code name}; null when the key is not letters
     * and digits, or the settings name no screen of a component for it.
     */
    public static Map<String, String> screenOf(Delegator delegator, String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            return null;
        }
        return parse(EntityUtilProperties.getPropertyValue(RESOURCE, PREFIX + key, delegator));
    }

    /** A setting read as a screen's location#name, which must be a component's. */
    static Map<String, String> parse(String setting) {
        if (setting == null || !setting.startsWith(COMPONENT)) {
            return null;
        }
        int hash = setting.lastIndexOf('#');
        if (hash <= COMPONENT.length() || hash == setting.length() - 1) {
            return null;
        }
        return UtilMisc.toMap("location", setting.substring(0, hash), "name", setting.substring(hash + 1));
    }
}
