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

This plugin adds an Order-by-Order, Constrained MRP to Apache OFBiz, next to its own copy of the classic
Unconstrained run. Each demand is planned in priority order, down its whole Bill of Materials, against the machine
time and material still left, before the next demand gets its turn. Every proposed Requirement is pegged to the
demands it serves, with the date the demand needed it, the date the plan can achieve, and whether it is Late or
Short.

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
- `entitydef/entitymodel_view.xml`: view entities for its screens.
- `data/MasterPlannerSeedData.xml`: its seed data; `data/MasterPlannerDemoData.xml`, its demo data.

What it adds to facilities and products is set under Planning Setup: Facility Planning, a section of a facility's own
page (its default MRP mode, default planning rule, production time fence); Facility Group Planning, a section of a
group's own page (its default planning rule and level); a facility's Calendars tab (the working calendar it keeps for
each purpose, such as SHIPPING, on which its days to ship are counted); Facility Associations and Facility Group
Associations (the transfer lanes, with the transfer time fence); Product Facility (Catalog's own screen, where a
product's minimum stock, reorder quantity and days to ship at a facility are set); Product Facility Association (a
product's lanes); Supplier Product (Catalog's own supplier screen, with the lead time and the purchasing time fence also
in its list). Parties holds Party Manager's own find, party group and profile screens, copied as they are, with the
profile showing a party's information, contact information, identification numbers and roles, so a supplier can be set
up and given the SUPPLIER role. Facilities and Facility Groups are Facility's own screens, and Products holds Catalog's
own find, edit and associations screens, copied as they are with only the tabs a planner needs: a facility's record,
groups and locations; a facility group's record, rollups and facilities; a product's record and associations. Bill of
Materials, Routings, Routing Tasks and Calendars are Manufacturing's own screens, copied as they are; a routing task
gains a tab for its alternate and simultaneous resources. Fixed Assets has Accounting's own create and edit form.

## Install

1. Put this directory in `plugins/masterplanner`.
2. Load the seed data: `./gradlew "ofbiz --load-data readers=seed"`.
3. Optionally load the demo data: `./gradlew "ofbiz --load-data readers=demo"`. The transfer network demo needs the
   demo data and plant first, and then `./gradlew "ofbiz --load-data readers=mrpTransferDemo"`. The demo plant
   set up for planning needs both, and then `./gradlew "ofbiz --load-data readers=mrpPlantSetupDemo"`.
4. Start OFBiz. The application is the **Supply Chain Planner** tab, mounted at `/masterplanner`, with Master Planner
   as its first module, under two tabs: Planning Setup (its settings for facilities, facility groups and products)
   and Master Planning (running MRP and its results); later planning modules join it there. It opens on its own
   `MASTERPLANNER` permissions, and its pages and services check them through its own permission service. The stock
   services it calls check their own rights, so its admin groups also hold the stock create, update and delete rights
   those services check, never a stock view or admin right. Its seed data adds two groups, MPADMIN (Master Planner
   Admin) and SCPADMIN (Supply Chain Planner Admin, for every Supply Chain Planner solution installed), which see
   only the planning application, and its demo data the users `mpadmin` and `scpadmin` in them, with the demo
   password, to be changed at first login.

## Demo plant

The skateboard plant of the Manufacturing how-to series on the OFBiz cwiki is part of the demo data, on
readers of its own, so a standard `loadAll` never loads it:

- on top of OFBiz's demo data: `./gradlew "ofbiz --load-data readers=mrpPlantDemo"`;
- stand-alone, on a database with seed data only, with its own company, `admin` login and permissions:
  `./gradlew "ofbiz --load-data readers=seed,seed-initial,mrpPlantBootstrap,mrpPlantDemo"`.

The finite-capacity integration suite loads the plant itself.

## What it does

- **Constrained MRP** (OFBIZ-13462): books machine time against the working calendars and material against what is
  on hand and on order, and records the achievable date next to the date each demand needed. Run it from Run MRP,
  per facility, with the facility's default mode set in its Facility Planning section.
- **Requirement Pegging** (OFBIZ-13787): every Requirement of both runs is pegged to the demands it serves, with the
  main constraint that made a demand Late or Short. The Unconstrained plan itself is the classic one.
- **Planning rules** (OFBIZ-13628): a named set of settings, e.g., the demand priority ladder and the use of idle
  capacity, decides how a run plans, without any code change.
- **Facility Group runs** (OFBIZ-13630): a whole network of facilities is planned in one run, level by level.
- **Transfer planning** (OFBIZ-13666): a shortfall at a store or DC is covered from its configured source facilities
  first, and only what cannot be covered that way is made or bought.
- **Component substitution** (OFBIZ-13794): a component short at a facility can be covered from the spare stock of
  its substitutes before transfers, make or buy.
- **Demand aggregation** (OFBIZ-13788): the demands of one product due in the same day(s) or week(s) are planned as
  one batch, while each demand keeps its own peg.
- **Requirement aggregation** (OFBIZ-13832): the purchase and transfer requirements of one facility and product are
  merged per day or week across demands. Production run requirements are never merged.
- **Planning time fences** (OFBIZ-13900): a rule can have a run honour the purchasing fence set on a supplier's
  product, the production fence set on a facility and the transfer fence set on a facility lane, so no new supply is
  proposed inside them and a demand they hold back shows Late, with the fence as its reason. Firm supply is never
  moved.
- **Scenario Planning** (OFBIZ-13918): a facility keeps a plan per mode and planning rule, so plans of other rules stay
  to be compared. A run ticked Simulation on Run MRP writes its requirements as Simulated, beside the proposed plan,
  and nothing plans from them; a simulation replaces only the earlier simulation of its facility, mode and rule, and a
  real run only the earlier proposed plan. A simulated requirement is approved or rejected, one by one or the whole
  simulation at once from the MRP Log, and never proposed; a simulation can also be deleted. A run's header stays as
  long as a requirement approved or rejected from it remains, so it can be traced back to its run, and keeps saying
  whether it was a simulation. Compare Scenarios shows any number of a facility's runs, or of a facility group's group
  runs, against one picked as the baseline, facility by facility: per demand type how many demands each planned and
  how many of them are Late or Short, then the requirements raised per product.
  Which plan to act on is the planner's call: nothing warns.
- **Planned yield** (OFBIZ-13976): a yield entered per product on a routing or its operations, on the Yields tab of
  Routing or Routing Task under Planning Setup, has both runs start enough units for the good units needed, and each
  part is needed for the units expected to reach the operation consuming it. Enter the product's own losses as its
  yield only: the quantity per unit on a BoM line stays what one unit consumes, and the scrap factor the component's
  own loss. A planner who has raised either to cover the product's losses should take that out before entering a
  yield, or the loss is counted twice.
- **Unconstrained with planning rules** (OFBIZ-13989): ticking Apply planning rules on Run MRP for an Unconstrained run plans it
  under the facility's planning rule exactly as a Constrained run, except for capacity: every operation runs on its
  primary resource, which runs any number of operations at once, each in its calendar's working hours. The settings
  for alternate resources, splitting and idle capacity are not read. Set against the Constrained plan of the same
  rule, it shows what capacity costs. A facility with no rule is planned under the seeded rule Engine default
  (`MRP_ENGINE_DEFAULT`), which plans as the engine does under no rule and cannot be changed; copy it to plan
  differently. Unticked, the Unconstrained run is the classic one, and the two plans are kept side by side.

## Tests

Unit tests: `./gradlew test`. Integration suites: `./gradlew "ofbiz --test component=masterplanner"`, on a database loaded
with the seed and demo data.
