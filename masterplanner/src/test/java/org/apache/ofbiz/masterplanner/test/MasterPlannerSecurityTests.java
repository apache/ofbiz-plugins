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
package org.apache.ofbiz.masterplanner.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.ofbiz.base.component.ComponentConfig;
import org.apache.ofbiz.base.component.ComponentException;
import org.apache.ofbiz.base.util.UtilMisc;
import org.apache.ofbiz.entity.GenericValue;
import org.apache.ofbiz.entity.util.EntityQuery;
import org.apache.ofbiz.security.Security;
import org.apache.ofbiz.security.SecurityFactory;
import org.apache.ofbiz.service.DispatchContext;
import org.apache.ofbiz.service.ModelService;
import org.apache.ofbiz.service.ServiceUtil;
import org.apache.ofbiz.testtools.JunitJupiterTest;
import org.apache.ofbiz.testtools.JupiterTestHelper;
import org.apache.ofbiz.webapp.control.LoginWorker;
import org.junit.jupiter.api.Test;

/**
 * The groups and demo users Master Planner ships: what each may do, and which applications its bar shows. The suite
 * only reads the seed and demo rows, so it leaves the database as it found it.
 */
@JunitJupiterTest
public class MasterPlannerSecurityTests implements JupiterTestHelper {

    private static final List<String> ADMIN_GROUPS = UtilMisc.toList("MPADMIN", "SCPADMIN");
    private static final List<String> GRANTED = UtilMisc.toList("MASTERPLANNER_ADMIN", "FACILITY_CREATE",
            "CATALOG_UPDATE");
    /** The stock applications, whose _VIEW or _ADMIN would put them on the bar of a Master Planner admin. */
    private static final List<String> STOCK_APPS = UtilMisc.toList("PARTYMGR", "CATALOG", "FACILITY", "ORDERMGR",
            "ACCOUNTING", "MANUFACTURING", "WORKEFFORTMGR", "MARKETING", "SFA", "CONTENTMGR", "HUMANRES", "SETUP",
            "OFBTOOLS", "WEBTOOLS");
    /** Stock permission services and stock application permissions, which the plugin's own code never names. */
    private static final Pattern STOCK_CHECK = Pattern.compile("service-name=\"(manufacturingPermissionService|"
            + "facilityGenericPermission|checkProductFacilityRelatedPermission|partyBasePermissionCheck|"
            + "partyContactMechPermissionCheck|productGenericPermission|workEffortGenericPermission)\"|"
            + "if-has-permission permission=\"(PARTYMGR|CATALOG|FACILITY|ORDERMGR|ACCOUNTING|MANUFACTURING|"
            + "WORKEFFORTMGR)\"|hasEntityPermission\\(['\"](PARTYMGR|CATALOG|MANUFACTURING)");
    private static final Pattern SERVICE_EVENT = Pattern.compile("<event type=\"service(?:-multi)?\"[^>]*invoke=\""
            + "([^\"]+)\"");

    private GenericValue user(String userLoginId) throws Exception {
        GenericValue userLogin = EntityQuery.use(getDelegator()).from("UserLogin")
                .where("userLoginId", userLoginId).queryOne();
        assertNotNull(userLogin, userLoginId + " is loaded with the demo data");
        return userLogin;
    }

    /** The applications on both menus of the bar, the main one and the secondary one, that the user can open. */
    private List<ComponentConfig.WebappInfo> appBar(GenericValue userLogin) throws Exception {
        Security security = SecurityFactory.getInstance(getDelegator());
        List<ComponentConfig.WebappInfo> bar = new ArrayList<>();
        for (String menuName : UtilMisc.toList("main", "secondary")) {
            bar.addAll(LoginWorker.getAppBarWebInfos(security, userLogin, "default-server", menuName));
        }
        return bar;
    }

    /** An application that asks no permission at all, which OFBiz shows to every user who logs in. */
    private static boolean openToEveryone(ComponentConfig.WebappInfo info) {
        return info.getAccessPermission().isEmpty() && Stream.of(info.getBasePermission())
                .allMatch(permission -> permission.isEmpty() || "NONE".equals(permission));
    }

    /** Each admin group holds its rights by grant, and nothing of the applications it was not sold. */
    @Test
    public void testAdminGroupsHoldTheirRights() throws Exception {
        for (String groupId : ADMIN_GROUPS) {
            for (String permissionId : GRANTED) {
                assertNotNull(EntityQuery.use(getDelegator()).from("SecurityGroupPermission")
                        .where("groupId", groupId, "permissionId", permissionId).filterByDate().queryFirst(),
                        groupId + " has " + permissionId);
            }
            List<String> notGranted = new ArrayList<>(UtilMisc.toList("IMPERSONATE_ADMIN"));
            for (String app : STOCK_APPS) {
                notGranted.add(app + "_VIEW");
                notGranted.add(app + "_ADMIN");
            }
            for (String permissionId : notGranted) {
                assertEquals(0L, EntityQuery.use(getDelegator()).from("SecurityGroupPermission")
                        .where("groupId", groupId, "permissionId", permissionId).queryCount(),
                        groupId + " lacks " + permissionId);
            }
        }
    }

    /** _ADMIN covers every action, so the admins may view, create, update and delete in Master Planner. */
    @Test
    public void testAdminCoversEveryAction() throws Exception {
        Security security = SecurityFactory.getInstance(getDelegator());
        for (String userLoginId : UtilMisc.toList("mpadmin", "scpadmin", "admin")) {
            GenericValue userLogin = user(userLoginId);
            for (String action : UtilMisc.toList("_VIEW", "_CREATE", "_UPDATE", "_DELETE")) {
                assertTrue(security.hasEntityPermission("MASTERPLANNER", action, userLogin), userLoginId + action);
            }
        }
    }

    /** The demo users are enabled, in their groups, and must choose a password at first login. */
    @Test
    public void testDemoUsers() throws Exception {
        assertDemoUser("mpadmin", "MPADMIN");
        assertDemoUser("scpadmin", "SCPADMIN");
    }

    private void assertDemoUser(String userLoginId, String groupId) throws Exception {
        GenericValue userLogin = user(userLoginId);
        assertEquals("Y", userLogin.getString("requirePasswordChange"), userLoginId);
        assertFalse("N".equals(userLogin.getString("enabled")), userLoginId + " is enabled");
        assertNotNull(EntityQuery.use(getDelegator()).from("UserLoginSecurityGroup")
                .where("userLoginId", userLoginId, "groupId", groupId).filterByDate().queryFirst(), userLoginId);
    }

    /**
     * The bar shows the admins Master Planner, and no other application that asks for a permission: none of the stock
     * applications, nor WebTools. An application that asks none, as the framework's REST API, is shown by OFBiz to
     * every user and is left out. Admin still sees Master Planner. Other plugins of the checkout are not asserted,
     * since their permissions are theirs.
     */
    @Test
    public void testApplicationBar() throws Exception {
        for (String userLoginId : UtilMisc.toList("mpadmin", "scpadmin")) {
            List<ComponentConfig.WebappInfo> bar = appBar(user(userLoginId));
            List<String> names = bar.stream().map(ComponentConfig.WebappInfo::getName).collect(Collectors.toList());
            assertTrue(names.contains("masterplanner"), userLoginId + " sees Master Planner, saw " + names);
            List<String> others = bar.stream().filter(info -> !"masterplanner".equals(info.getName()))
                    .filter(info -> !openToEveryone(info)).map(ComponentConfig.WebappInfo::getName)
                    .collect(Collectors.toList());
            assertEquals(List.of(), others, userLoginId + " sees no other application");
        }
        assertTrue(appBar(user("admin")).stream().anyMatch(info -> "masterplanner".equals(info.getName())),
                "admin sees Master Planner");
    }

    private static Path componentRoot() throws ComponentException {
        return Paths.get(ComponentConfig.getRootLocation("masterplanner"));
    }

    /**
     * Every stock service a Master Planner page calls passes its own permission check for the admins, evaluated the
     * way the service dispatcher does, so Planning Setup works for them although no stock application is open to
     * them. The failures name each service and what it refused, which is how the stock rights were chosen.
     */
    @Test
    public void testStockServicesOfMasterPlannerPagesPass() throws Exception {
        String controller = Files.readString(componentRoot().resolve("webapp/masterplanner/WEB-INF/controller.xml"),
                StandardCharsets.UTF_8);
        Set<String> services = new TreeSet<>();
        Matcher event = SERVICE_EVENT.matcher(controller);
        while (event.find()) {
            services.add(event.group(1));
        }
        DispatchContext dctx = getDispatcher().getDispatchContext();
        List<String> refused = new ArrayList<>();
        for (String userLoginId : UtilMisc.toList("mpadmin", "scpadmin")) {
            Map<String, Object> context = UtilMisc.toMap("userLogin", user(userLoginId), "locale", Locale.getDefault());
            for (String serviceName : services) {
                ModelService model = dctx.getModelService(serviceName);
                Map<String, Object> result = model.getModelPermission() != null ? model.evalPermission(dctx, context)
                        : model.evalPermissions(dctx, context);
                if (ServiceUtil.isError(result) || ServiceUtil.isFailure(result)
                        || Boolean.FALSE.equals(result.get("hasPermission"))) {
                    refused.add(userLoginId + " " + serviceName + ": " + ServiceUtil.getErrorMessage(result)
                            + " " + result.get("failMessage"));
                }
            }
        }
        assertTrue(refused.isEmpty(), "refused: " + refused);
    }

    /** The plugin's own services, screens and scripts check only Master Planner's permission, never a stock one. */
    @Test
    public void testNoStockPermissionInThePlugin() throws IOException, ComponentException {
        List<String> found = new ArrayList<>();
        for (String folder : UtilMisc.toList("servicedef", "widget", "template", "src/main/groovy")) {
            try (Stream<Path> files = Files.walk(componentRoot().resolve(folder))) {
                for (Path file : files.filter(Files::isRegularFile).collect(Collectors.toList())) {
                    Matcher stock = STOCK_CHECK.matcher(Files.readString(file, StandardCharsets.UTF_8));
                    while (stock.find()) {
                        found.add(componentRoot().relativize(file) + ": " + stock.group());
                    }
                }
            }
        }
        assertTrue(found.isEmpty(), "stock permission checks: " + found);
    }
}
