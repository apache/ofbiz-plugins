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
*/
package org.apache.ofbiz.masterplanner

import org.apache.ofbiz.base.util.ObjectType
import org.apache.ofbiz.entity.condition.EntityOperator
import org.apache.ofbiz.entity.condition.EntityCondition

productId = parameters.productId

// get the lookup flag
lookupFlag = parameters.lookupFlag

// blank param list
paramList = ''
inventoryList = []

if (lookupFlag) {
    paramList = paramList + '&lookupFlag=' + lookupFlag
    andExprs = []

    //define main condition
    mainCond = null

    // now do the filtering

    eventDate = parameters.eventDate
    if (eventDate?.length() > 8) {
        eventDate = eventDate.trim()
        if (eventDate.length() < 14) {
            eventDate = eventDate + ' ' + '00:00:00.000'
        }
        paramList = paramList + '&eventDate=' + eventDate
        andExprs.add(EntityCondition.makeCondition('eventDate', EntityOperator.GREATER_THAN,
                ObjectType.simpleTypeOrObjectConvert(eventDate, 'Timestamp', null, null)))
    }

    if (productId) {
        paramList = paramList + '&productId=' + productId
        andExprs.add(EntityCondition.makeCondition('productId', EntityOperator.EQUALS, productId))
    }

    // Filter by the MRP mode that produced the events, so a Constrained plan can be reviewed
    // independently of an Unconstrained one (each mode's plan is kept until its own next run).
    mrpModeEnumId = parameters.mrpModeEnumId
    if (mrpModeEnumId) {
        paramList = paramList + '&mrpModeEnumId=' + mrpModeEnumId
        andExprs.add(EntityCondition.makeCondition('mrpModeEnumId', EntityOperator.EQUALS, mrpModeEnumId))
    }
    // A facility-group run writes one plan per member, so its findings are read one plan at a time.
    mrpId = parameters.mrpId
    if (mrpId) {
        paramList = paramList + '&mrpId=' + mrpId
        andExprs.add(EntityCondition.makeCondition('mrpId', EntityOperator.EQUALS, mrpId))
    }
    // INITIAL_QOH is rendered as the per-product opening balance, and ERROR events as separate red notices,
    // so both stay out of the event rows.
    andExprs.add(EntityCondition.makeCondition('mrpEventTypeId', EntityOperator.NOT_EQUAL, 'INITIAL_QOH'))
    andExprs.add(EntityCondition.makeCondition('mrpEventTypeId', EntityOperator.NOT_EQUAL, 'ERROR'))
    // Show REQUIRED_MRP (below-minimum demand) only when it carries an actual requirement: the constrained
    // engine records the safety-stock demand there with a real (negative) quantity, so it belongs in the plan;
    // the classic engine writes a zero-quantity REQUIRED_MRP marker, which stays hidden.
    andExprs.add(EntityCondition.makeCondition(
            EntityCondition.makeCondition('mrpEventTypeId', EntityOperator.NOT_EQUAL, 'REQUIRED_MRP'),
            EntityOperator.OR,
            EntityCondition.makeCondition('quantity', EntityOperator.NOT_EQUAL, 0.0d)))

    mainCond = EntityCondition.makeCondition(andExprs, EntityOperator.AND)

    if ( mainCond) {
        // do the lookup
        inventoryList = from('MrpEvent').where(mainCond).orderBy('productId', 'eventDate').queryList()
    }

    context.inventoryList = inventoryList
}
context.paramList = paramList

// MRP mode descriptions, resolved once here (cached) so the template renders the mode without a
// per-row entity lookup. An event with no mode stamp renders blank.
mrpModeOptions = from('Enumeration').where('enumTypeId', 'MRP_MODE').orderBy('sequenceId').cache(true).queryList()
context.mrpModeDescriptions = mrpModeOptions.collectEntries { [(it.enumId): it.get('description', context.locale)] }
// Options for the MRP mode search drop-down on the lookup form.
context.mrpModeOptions = mrpModeOptions

// set the page parameters
viewIndex = Integer.valueOf(parameters.VIEW_INDEX  ?: 0)
viewSize = parameters.VIEW_SIZE ? Integer.valueOf(parameters.VIEW_SIZE) : modelTheme.getDefaultViewSize() ?: 20
listSize = 0
if (inventoryList) {
    listSize = inventoryList.size()
}

lowIndex = viewIndex * viewSize
highIndex = (viewIndex + 1) * viewSize
if (listSize < highIndex) {
    highIndex = listSize
}
if ( highIndex < 1 ) {
    highIndex = 0
}
context.viewIndex = viewIndex
context.listSize = listSize
context.highIndex = highIndex
context.lowIndex = lowIndex
context.viewSize = viewSize
