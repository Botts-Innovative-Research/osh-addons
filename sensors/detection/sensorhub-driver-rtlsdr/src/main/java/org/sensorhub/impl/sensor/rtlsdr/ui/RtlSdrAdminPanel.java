/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2026 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/
package org.sensorhub.impl.sensor.rtlsdr.ui;

import com.vaadin.ui.Component;
import com.vaadin.ui.HasComponents;
import com.vaadin.ui.TabSheet;
import com.vaadin.ui.VerticalLayout;
import org.sensorhub.api.module.ModuleConfig;
import org.sensorhub.api.sensor.ISensorModule;
import org.sensorhub.impl.sensor.rtlsdr.RtlSdrDriver;
import org.sensorhub.ui.SensorAdminPanel;
import org.sensorhub.ui.data.MyBeanItem;

public class RtlSdrAdminPanel extends SensorAdminPanel {
    private static final long serialVersionUID = 1L;

    protected RtlSdrSpectrumComponent spectrumComponent;
    protected VerticalLayout spectrumLayout;

    @Override
    public void build(MyBeanItem<ModuleConfig> configItem, ISensorModule<?> module) {
        super.build(configItem, module);

        if (module instanceof RtlSdrDriver) {
            RtlSdrDriver driver = (RtlSdrDriver) module;
            buildSpectrumDisplay(driver);
        }
    }

    protected void buildSpectrumDisplay(RtlSdrDriver driver) {
        spectrumLayout = new VerticalLayout();
        spectrumLayout.setMargin(true);
        spectrumLayout.setSpacing(true);
        spectrumLayout.setWidth("100%");
        spectrumLayout.setHeightUndefined();

        spectrumComponent = new RtlSdrSpectrumComponent(driver);
        spectrumComponent.setWidth("100%");
        spectrumComponent.setHeight("780px");
        spectrumLayout.addComponent(spectrumComponent);

        // Put the spectrum in its own tab, first and selected, next to General / README
        TabSheet configTabs = findTabSheet(this);
        if (configTabs != null) {
            configTabs.addTab(spectrumLayout, "Spectrum", null, 0);
            configTabs.setSelectedTab(spectrumLayout);

            configTabs.addSelectedTabChangeListener(event -> {
                Component selected = event.getTabSheet().getSelectedTab();

                // The browser-side widget is rebuilt whenever the tab is shown again,
                // so resend the current receiver state
                if (selected == spectrumLayout) {
                    spectrumComponent.pushFullState();
                }

                // The README tab shows only the README: hide the Data Source Info, Outputs and
                // Command Inputs sections that the base panel adds below the tabs
                boolean readme = "README".equals(event.getTabSheet().getTab(selected).getCaption());
                setSectionsBelowTabsVisible(configTabs, !readme);
            });
        } else {
            // Fallback if the base panel layout ever changes: show it as a panel under the title
            com.vaadin.ui.Panel spectrumPanel = newPanel("Live RF Spectrum & Waterfall");
            spectrumPanel.setContent(spectrumLayout);
            addComponent(spectrumPanel, Math.min(2, getComponentCount()));
        }
    }

    /**
     * Shows or hides every component of this panel that comes after the one holding the tabs.
     * Visibility is toggled rather than moving the sections into a tab, because the base panel
     * refreshes them in place (replaceComponent on this layout).
     */
    private void setSectionsBelowTabsVisible(TabSheet tabs, boolean visible) {
        boolean afterTabs = false;
        for (Component c : this) {
            if (afterTabs) {
                c.setVisible(visible);
            } else if (c == tabs || (c instanceof HasComponents && contains((HasComponents) c, tabs))) {
                afterTabs = true;
            }
        }
    }

    private static boolean contains(HasComponents parent, Component target) {
        for (Component c : parent) {
            if (c == target || (c instanceof HasComponents && contains((HasComponents) c, target))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the module's configuration TabSheet (General, README, ...) built by DefaultModulePanel.
     */
    private static TabSheet findTabSheet(HasComponents parent) {
        for (Component c : parent) {
            if (c instanceof TabSheet) {
                return (TabSheet) c;
            }
            if (c instanceof HasComponents && !(c instanceof com.vaadin.ui.Panel)) {
                TabSheet found = findTabSheet((HasComponents) c);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
