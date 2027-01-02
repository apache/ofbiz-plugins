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

import java.util.Collections;
import java.util.Map;

/**
 * A condition that must stop a Constrained run rather than let it write a wrong plan — a facility with two levels
 * (design §3.8), or two facilities' events colliding on one key (§9.2). It carries a label and its parameters, so
 * the code that finds the condition needs no locale; the service turns it into the run's error message.
 */
public final class MrpRunFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final String label;
    private final transient Map<String, Object> params;

    /**
     * A failure that stops the run with the given message.
     *
     * @param label the ManufacturingUiLabels key of the message that explains why the run stopped
     * @param params the label's parameters; null for none
     */
    public MrpRunFailure(String label, Map<String, Object> params) {
        super(label + " " + params);
        this.label = label;
        this.params = params == null ? Collections.emptyMap() : params;
    }

    /** The ManufacturingUiLabels key of the run's error message. */
    public String getLabel() {
        return label;
    }

    /** The label's parameters, never null. */
    public Map<String, Object> getParams() {
        return params;
    }
}
