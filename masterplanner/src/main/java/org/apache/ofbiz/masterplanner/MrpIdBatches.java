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

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts a list of ids into lists short enough for one {@code IN} condition each, so a statement naming the
 * requirements or runs of a large plan stays within what every database accepts.
 */
final class MrpIdBatches {

    /** How many ids one statement names. */
    static final int SIZE = 500;

    private MrpIdBatches() {
    }

    /**
     * The ids in order, in lists of at most {@link #SIZE}; views of {@code ids}, so not to be kept past a change to it.
     *
     * @param ids the ids to cut
     * @return the batches, none of them empty; no batch at all for no ids
     */
    static List<List<String>> of(List<String> ids) {
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += SIZE) {
            batches.add(ids.subList(from, Math.min(from + SIZE, ids.size())));
        }
        return batches;
    }
}
