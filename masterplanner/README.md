<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

# Master Planner (masterplanner)

This plugin adds Master Planner to Apache OFBiz: its own copy of the classic, Unconstrained MRP run. Requirement
Pegging, which ties every proposed Requirement to the demands it serves, and an Order-by-Order, Constrained MRP that
plans each demand in priority order against the machine time and material still left follow in later changes.

Stock MRP stays as shipped: the plugin has services, screens and labels of its own under its own names, and reads and
writes the stock entities as they are.

Stock MRP and Master Planner keep their MRP events in the same MrpEvent records, and a stock MRP run removes every
MRP event and the proposed requirements of the facility it plans, Master Planner's included, so an instance plans
with one of the two.

## Before you install it

Nothing outside the plugin needs changing.

## Install

1. Put this directory in `plugins/masterplanner`.
2. Start OFBiz. The application is the **Supply Chain Planner** tab, mounted at `/masterplanner`, with Master Planner
   as its first module, under the Master Planning tab (running MRP and its results); later planning modules join it
   there. It opens on its own `MASTERPLANNER` permissions, and its pages and services check them through its own
   permission service. The stock services it calls check their own rights, so its admin groups also hold the stock
   create, update and delete rights those services check, never a stock view or admin right. Its seed data adds two
   groups, MPADMIN (Master Planner Admin) and SCPADMIN (Supply Chain Planner Admin, for every Supply Chain Planner
   solution installed), which see only the planning application, and its demo data the users `mpadmin` and `scpadmin`
   in them, with the demo password, to be changed at first login.

## What it does

- **Master Planner shell** (OFBIZ-13929): the plugin, the Supply Chain Planner application, and its own copy of
  the classic, Unconstrained MRP run, which plans exactly as stock MRP does. Run it from Run MRP, per facility.

## Tests

Unit tests: `./gradlew test`. The integration suites come with the Constrained run.
