package com.blms.ui.controller;

import com.blms.domain.UserRole;
import com.blms.dto.LoginResult;
import com.blms.ui.navigation.SceneManager;
import com.blms.ui.navigation.View;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.StackPane;

import java.util.List;

/**
 * OWNER: Ismail. Icon rail + content area (UC01 step 4 "loads the Pipeline main dashboard").
 * A3 design (Sufiyan's mockups, CONFLICTS.md S-007): the rail button of the open screen is highlighted.
 */
public class MainShellViewController {

    @FXML private StackPane contentArea;
    @FXML private Label userLabel;
    @FXML private Tooltip userTooltip;
    @FXML private Button dashboardButton;
    @FXML private Button leadsButton;
    @FXML private Button importButton;
    @FXML private Button exportButton;
    @FXML private Button workspaceSettingsButton;

    @FXML
    private void initialize() {
        SceneManager.registerContentArea(contentArea);
    }

    public void setLoginResult(LoginResult result) {
        String name = result.username() == null ? "" : result.username();
        userLabel.setText(name.length() >= 2 ? name.substring(0, 2).toUpperCase() : name.toUpperCase());
        userTooltip.setText(name + " (" + (result.role() == UserRole.ADMIN ? "Administrator" : "Sales representative")
                + ")");
        boolean admin = result.role() == UserRole.ADMIN;       // UC02 precondition: setup privileges
        workspaceSettingsButton.setVisible(admin);
        workspaceSettingsButton.setManaged(admin);
        onDashboard();
    }

    @FXML private void onDashboard() { open(View.DASHBOARD, dashboardButton); }
    @FXML private void onLeads() { open(View.LEADS, leadsButton); }
    @FXML private void onImportCsv() { open(View.CSV_IMPORT, importButton); }
    @FXML private void onExport() { open(View.EXPORT, exportButton); }
    @FXML private void onWorkspaceSettings() { open(View.WORKSPACE_SETTINGS, workspaceSettingsButton); }

    @FXML
    private void onLogout() {
        SceneManager.switchTo(View.LOGIN);
    }

    private void open(View view, Button railButton) {
        for (Button b : List.of(dashboardButton, leadsButton, importButton, exportButton, workspaceSettingsButton)) {
            b.getStyleClass().remove("active");
        }
        railButton.getStyleClass().add("active");
        SceneManager.showInShell(view);
    }
}
