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

This plugin adds Master Planner to Apache OFBiz: its own copy of the classic, Unconstrained MRP run, whose every
proposed Requirement is pegged to the demands it serves, with the date the demand needed it, the date the plan can
achieve, and whether it is Late. An Order-by-Order, Constrained MRP that plans each demand in priority order against
the machine time and material still left follows in a later change.

Stock MRP stays as shipped: the plugin has services, screens and labels of its own under its own names, and reads and
writes the stock entities, adding fields of its own to some of them.

Stock MRP and Master Planner keep their MRP events in the same MrpEvent records, and a stock MRP run removes every
MRP event and the proposed requirements of the facility it plans, Master Planner's included, so an instance plans
with one of the two.

## Before you install it

Nothing outside the plugin needs changing. It brings its own data model, which the entity engine adds to
the database at start-up:

- `entitydef/entitymodel.xml`: its own entities, and the fields, relations and indexes it adds to stock
  entities with `extend-entity`, under their own names.
- `data/MasterPlannerSeedData.xml`: its seed data.

## Install

1. Put this directory in `plugins/masterplanner`.
2. Load the seed data: `./gradlew "ofbiz --load-data readers=seed"`.
3. Start OFBiz. The application is the **Supply Chain Planner** tab, mounted at `/masterplanner`, with Master Planner
   as its first module, under the Master Planning tab (running MRP and its results); later planning modules join it
   there. It opens on its own `MASTERPLANNER` permissions, and its pages and services check them through its own
   permission service. The stock services it calls check their own rights, so its admin groups also hold the stock
   create, update and delete rights those services check, never a stock view or admin right. Its seed data adds two
   groups, MPADMIN (Master Planner Admin) and SCPADMIN (Supply Chain Planner Admin, for every Supply Chain Planner
   solution installed), which see only the planning application, and its demo data the users `mpadmin` and `scpadmin`
   in them, with the demo password, to be changed at first login.

## What it does

- **Master Planner shell** (OFBIZ-13929, OFBIZ-13930): the plugin, its data model, the Supply Chain Planner
  application, and its own copy of the classic, Unconstrained MRP run, which plans as stock MRP does apart from the
  corrections of OFBIZ-13930. Run it from Run MRP, per facility.
- **Requirement Pegging** (OFBIZ-13787): every Requirement the run proposes is pegged to the demands it serves, with
  the lead time that made a demand Late. The plan itself is the classic one.

## Tests

Unit tests: `./gradlew test`. The integration suites come with the Constrained run.
