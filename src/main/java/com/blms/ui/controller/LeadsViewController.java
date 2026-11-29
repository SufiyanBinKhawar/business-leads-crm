package com.blms.ui.controller;

import com.blms.app.AppContext;
import com.blms.controller.LeadController;
import com.blms.controller.OutreachController;
import com.blms.domain.Contact;
import com.blms.domain.Lead;
import com.blms.domain.PipelineStatus;
import com.blms.dto.LeadFilter;
import com.blms.exception.BlmsException;
import com.blms.ui.navigation.SceneManager;
import com.blms.ui.navigation.View;
import com.blms.ui.util.AlertHelper;
import com.blms.ui.util.FxAsync;
import javafx.animation.PauseTransition;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.concurrent.Service;
import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * OWNER: Ismail. UC06 Manage Existing Leads screen, A3 design "Rail + saved views" (Sufiyan's mockups,
 * CONFLICTS.md S-007). Each saved view and industry is a LeadController.filterLeads(new LeadFilter(...)) call
 * (UC06 SSD), so no backend change was needed. Talks ONLY to D5 controllers from AppContext; reads domain objects
 * via getters only (rule R3).
 */
public class LeadsViewController {

    /** One entry of the "Views" list: a saved LeadFilter (status / archived) with a title for the page header. */
    private record SavedView(String label, String subtitle, PipelineStatus status, boolean archived, String dot) { }

    private static final List<SavedView> VIEWS = List.of(
            new SavedView("All leads", "Every active prospect in the pipeline, from discovery to closed deals.",
                    null, false, "#12151C"),
            new SavedView("To qualify", "Discovered leads. Open one and move it to Qualified when it fits your ICP.",
                    PipelineStatus.DISCOVERED, false, "#9AA3B2"),
            new SavedView("Ready for outreach", "Qualified leads. Generate drafts, review them, then send.",
                    PipelineStatus.QUALIFIED, false, "#3D6BD6"),
            new SavedView("Contacted", "Leads that received an email. Log replies and move them on.",
                    PipelineStatus.CONTACTED, false, "#D99A2B"),
            new SavedView("Closed won", "Deals you won.", PipelineStatus.CLOSED_WON, false, "#0F7B5F"),
            new SavedView("Closed lost", "Deals that did not work out.", PipelineStatus.CLOSED_LOST, false, "#B42318"),
            new SavedView("Archived", "Archived (soft-deleted) leads. Open one to see its history.",
                    null, true, "#C9CDD3"));
    private static final String NOT_SET = "Not set";

    @FXML private VBox viewsBox;
    @FXML private VBox industriesBox;
    @FXML private Label viewTitle;
    @FXML private Label viewSubtitle;
    @FXML private TextField searchField;
    @FXML private ProgressIndicator loadingIndicator;
    @FXML private HBox workflowBox;
    @FXML private Label stepOneValue;
    @FXML private Label stepThreeValue;

    @FXML private Button addLeadButton;
    @FXML private Button clearFilterButton;
    @FXML private Button editLeadButton;
    @FXML private Button generateDraftsButton;
    @FXML private Button sendEmailsButton;
    @FXML private Label selectionCountLabel;

    @FXML private TableView<Lead> leadsTable;

    private LeadController leadController;
    private OutreachController outreachController;
    /** True while a UC09/UC11 background job runs: blocks a second click (no duplicate generation or sending). */
    private final BooleanProperty batchRunning = new SimpleBooleanProperty(false);
    private final PauseTransition searchDelay = new PauseTransition(Duration.millis(300));

    private SavedView currentView = VIEWS.get(0);
    /** Industry chosen in the panel (null = any, NOT_SET = leads without an industry). */
    private String currentIndustry;
    private final List<Button> viewButtons = new ArrayList<>();
    private final List<Label> viewCounts = new ArrayList<>();

    @FXML
    private void initialize() {
        leadController = AppContext.get().leadController();
        outreachController = AppContext.get().outreachController();

        buildViewsPanel();
        setupTable();
        setupToolbarBindings();
        searchDelay.setOnFinished(e -> onApplyFilter());
        searchField.textProperty().addListener((obs, old, now) -> searchDelay.playFromStart());

        selectView(VIEWS.get(0));
    }

    // ------------------------------------------------------------------ views panel

    private void buildViewsPanel() {
        for (SavedView view : VIEWS) {
            Label count = new Label();
            count.getStyleClass().add("view-count");
            Button b = panelItem(view.label(), view.dot(), count);
            b.setOnAction(e -> selectView(view));
            viewButtons.add(b);
            viewCounts.add(count);
            viewsBox.getChildren().add(b);
        }
    }

    /** A full-width panel row: [dot] label ........ count. */
    private static Button panelItem(String text, String dot, Label count) {
        HBox row = new HBox(10);
        row.setAlignment(Pos.CENTER_LEFT);
        if (dot != null) {
            row.getChildren().add(new Circle(4, Color.web(dot)));
        }
        Label label = new Label(text);
        label.getStyleClass().add("view-label");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        row.getChildren().addAll(label, spacer, count);
        Button b = new Button();
        b.setGraphic(row);
        b.getStyleClass().add("view-item");
        b.setMaxWidth(Double.MAX_VALUE);
        row.prefWidthProperty().bind(b.widthProperty().subtract(22));
        return b;
    }

    private void selectView(SavedView view) {
        currentView = view;
        for (int i = 0; i < VIEWS.size(); i++) {
            viewButtons.get(i).getStyleClass().remove("active");
            if (VIEWS.get(i) == view) {
                viewButtons.get(i).getStyleClass().add("active");
            }
        }
        viewTitle.setText(view.label());
        viewSubtitle.setText(view.subtitle());
        workflowBox.setVisible(view.status() == PipelineStatus.QUALIFIED);
        onApplyFilter();
    }

    private void selectIndustry(String industry) {
        currentIndustry = industry != null && industry.equals(currentIndustry) ? null : industry;   // click again = off
        onApplyFilter();
    }

    /** Counts per view and per industry, from one filterLeads call that includes archived leads. */
    private void updateCounts(List<Lead> everything) {
        Map<String, Integer> industries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < VIEWS.size(); i++) {
            SavedView v = VIEWS.get(i);
            long n = everything.stream().filter(l -> inView(l, v)).count();
            viewCounts.get(i).setText(String.valueOf(n));
        }
        for (Lead l : everything) {
            if (!l.isArchived()) {
                industries.merge(industryOf(l), 1, Integer::sum);
            }
        }
        long qualified = everything.stream().filter(l -> !l.isArchived() && l.getStatus() == PipelineStatus.QUALIFIED)
                .count();
        long contacted = everything.stream().filter(l -> !l.isArchived() && l.getStatus() == PipelineStatus.CONTACTED)
                .count();
        stepOneValue.setText(qualified + (qualified == 1 ? " qualified lead" : " qualified leads"));
        stepThreeValue.setText(contacted + " contacted so far");

        industriesBox.getChildren().clear();
        industries.forEach((name, n) -> {
            Label count = new Label(String.valueOf(n));
            count.getStyleClass().add("view-count");
            Button b = panelItem(name, null, count);
            b.getStyleClass().add("industry-item");
            if (name.equalsIgnoreCase(String.valueOf(currentIndustry))) {
                b.getStyleClass().add("active");
            }
            b.setOnAction(e -> selectIndustry(name));
            industriesBox.getChildren().add(b);
        });
    }

    private static boolean inView(Lead l, SavedView v) {
        if (v.archived()) {
            return l.isArchived();
        }
        return !l.isArchived() && (v.status() == null || v.status() == l.getStatus());
    }

    private static String industryOf(Lead l) {
        return l.getIndustry() == null || l.getIndustry().isBlank() ? NOT_SET : l.getIndustry().trim();
    }

    // ------------------------------------------------------------------ table

    private void setupTable() {
        leadsTable.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        Label emptyLabel = new Label("No leads in this view");
        emptyLabel.getStyleClass().add("hint");
        leadsTable.setPlaceholder(emptyLabel);

        TableColumn<Lead, String> companyCol = new TableColumn<>("Company");
        companyCol.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().getCompanyName()));
        companyCol.setCellFactory(c -> styledCell("cell-strong"));
        companyCol.setPrefWidth(200);

        TableColumn<Lead, Contact> contactCol = new TableColumn<>("Contact");
        contactCol.setCellValueFactory(d -> new SimpleObjectProperty<>(
                d.getValue().getContacts().isEmpty() ? null : d.getValue().getPrimaryContact()));
        contactCol.setCellFactory(c -> new TableCell<>() {
            @Override
            protected void updateItem(Contact contact, boolean empty) {
                super.updateItem(contact, empty);
                setText(null);
                if (empty || contact == null) {
                    setGraphic(null);
                    return;
                }
                Label name = new Label(contact.getFullName() == null ? "" : contact.getFullName());
                name.setStyle("-fx-font-size: 14px;");
                VBox box = new VBox(1, name);
                if (contact.getJobRole() != null && !contact.getJobRole().isBlank()) {
                    Label role = new Label(contact.getJobRole());
                    role.getStyleClass().add("cell-muted");
                    box.getChildren().add(role);
                }
                box.setAlignment(Pos.CENTER_LEFT);
                setGraphic(box);
            }
        });
        contactCol.setPrefWidth(190);

        TableColumn<Lead, String> emailCol = new TableColumn<>("Email");
        emailCol.setCellValueFactory(d -> {
            Lead lead = d.getValue();
            Contact c = lead.getContacts().isEmpty() ? null : lead.getPrimaryContact();
            return new SimpleStringProperty(c != null && c.getEmail() != null ? c.getEmail() : "");
        });
        emailCol.setPrefWidth(230);

        TableColumn<Lead, String> industryCol = new TableColumn<>("Industry");
        industryCol.setCellValueFactory(d -> new SimpleStringProperty(
                d.getValue().getIndustry() == null ? "" : d.getValue().getIndustry()));
        industryCol.setPrefWidth(110);

        TableColumn<Lead, Lead> stageCol = new TableColumn<>("Stage");
        stageCol.setCellValueFactory(d -> new SimpleObjectProperty<>(d.getValue()));
        stageCol.setCellFactory(c -> new TableCell<>() {
            @Override
            protected void updateItem(Lead lead, boolean empty) {
                super.updateItem(lead, empty);
                setText(null);
                if (empty || lead == null || lead.getStatus() == null) {
                    setGraphic(null);
                    return;
                }
                String key = lead.isArchived() ? "archived" : lead.getStatus().name().toLowerCase(Locale.ROOT);
                Label chip = new Label(lead.isArchived() ? "Archived" : stageName(lead.getStatus()));
                chip.getStyleClass().addAll("chip", "chip-" + key);
                setGraphic(chip);
            }
        });
        stageCol.setPrefWidth(120);

        TableColumn<Lead, String> createdCol = new TableColumn<>("Created");
        createdCol.setCellValueFactory(d -> {
            var dt = d.getValue().getCreatedAt();
            return new SimpleStringProperty(dt != null ? dt.toLocalDate().toString() : "");
        });
        createdCol.setCellFactory(c -> styledCell("cell-muted"));
        createdCol.setPrefWidth(100);

        leadsTable.getColumns().setAll(List.of(companyCol, contactCol, emailCol, industryCol, stageCol, createdCol));
        leadsTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS);

        // Row factory: double click opens the lead profile; archived rows are greyed.
        leadsTable.setRowFactory(tv -> {
            TableRow<Lead> row = new TableRow<>() {
                @Override
                protected void updateItem(Lead lead, boolean empty) {
                    super.updateItem(lead, empty);
                    getStyleClass().remove("row-archived");
                    if (!empty && lead != null && lead.isArchived()) {
                        getStyleClass().add("row-archived");
                    }
                }
            };
            row.setOnMouseClicked(event -> {
                if (event.getClickCount() == 2 && !row.isEmpty()) {
                    openLeadDetail(row.getItem());
                }
            });
            return row;
        });
    }

    private static TableCell<Lead, String> styledCell(String styleClass) {
        TableCell<Lead, String> cell = new TableCell<>() {
            @Override
            protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                setText(empty ? null : value);
            }
        };
        cell.getStyleClass().add(styleClass);
        return cell;
    }

    private static String stageName(PipelineStatus s) {
        String n = s.name().replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(n.charAt(0)) + n.substring(1);
    }

    private void setupToolbarBindings() {
        ObservableList<Lead> selected = leadsTable.getSelectionModel().getSelectedItems();
        // Edit enabled only when exactly 1 row is selected
        editLeadButton.disableProperty().bind(Bindings.size(selected).isNotEqualTo(1));
        // Generate / Send enabled only when 1+ rows are selected and no batch job is already running
        generateDraftsButton.disableProperty().bind(Bindings.isEmpty(selected).or(batchRunning));
        sendEmailsButton.disableProperty().bind(Bindings.isEmpty(selected).or(batchRunning));
        selected.addListener((ListChangeListener<Lead>) c -> updateSelectionLabel());
        leadsTable.itemsProperty().addListener((obs, old, now) -> updateSelectionLabel());
    }

    private void updateSelectionLabel() {
        int total = leadsTable.getItems() == null ? 0 : leadsTable.getItems().size();
        int size = leadsTable.getSelectionModel().getSelectedItems().size();
        String filter = currentIndustry == null ? "" : "  ·  industry: " + currentIndustry;
        selectionCountLabel.setText((size == 0 ? total + (total == 1 ? " lead" : " leads")
                : size + " of " + total + " selected") + filter);
    }

    // ------------------------------------------------------------------ loading (UC06 filterLeads)

    /**
     * UC06 SSD filterLeads(new LeadFilter(industry, status, search, showArchived)), off the JavaFX thread.
     * First an "everything" call for the panel counts, then the current view's own filter (so the controller's
     * currentFilter - used by saveLeadChanges - is the view the user sees).
     */
    @FXML
    private void onApplyFilter() {
        String search = searchField.getText() != null && !searchField.getText().isBlank()
                ? searchField.getText().trim() : null;
        String industry = currentIndustry == null || NOT_SET.equals(currentIndustry) ? null : currentIndustry;
        SavedView view = currentView;
        LeadFilter filter = new LeadFilter(industry, view.status(), search, view.archived());
        boolean notSet = NOT_SET.equals(currentIndustry);

        Service<List<List<Lead>>> task = new Service<>() {          // JavaFX Service (rule R8: no raw threads)
            @Override
            protected Task<List<List<Lead>>> createTask() {
                return new Task<>() {
                    @Override
                    protected List<List<Lead>> call() {
                        List<Lead> everything = leadController.filterLeads(new LeadFilter(null, null, null, true));
                        List<Lead> shown = leadController.filterLeads(filter);
                        return List.of(everything, shown);
                    }
                };
            }
        };
        loadingIndicator.visibleProperty().unbind();
        loadingIndicator.visibleProperty().bind(task.runningProperty());
        task.setOnSucceeded(e -> {
            List<Lead> everything = task.getValue().get(0);
            List<Lead> shown = task.getValue().get(1).stream()
                    .filter(l -> inView(l, view))
                    .filter(l -> !notSet || NOT_SET.equals(industryOf(l)))
                    .toList();
            updateCounts(everything);
            leadsTable.setItems(FXCollections.observableArrayList(shown));
        });
        task.setOnFailed(e -> {
            AlertHelper.error(task.getException());
            leadsTable.setItems(FXCollections.observableArrayList());
        });
        task.start();
    }

    @FXML
    private void onClearFilter() {
        currentIndustry = null;
        searchField.clear();
        searchDelay.stop();                                   // clear() would otherwise reload a second time
        selectView(VIEWS.get(0));
    }

    // ------------------------------------------------------------------ actions (unchanged behaviour)

    /** UC03 SSD requestNewLeadForm(): open View.LEAD_FORM dialog in add mode. */
    @FXML
    private void onAddLead() {
        try {
            SceneManager.DialogHandle<LeadFormViewController> handle = SceneManager.openDialog(View.LEAD_FORM);
            handle.controller().openForAdd(this::onApplyFilter);
            handle.stage().showAndWait();
        } catch (Exception e) {
            AlertHelper.error(e);
        }
    }

    /** UC06 SSD editLead(leadId): open View.LEAD_FORM dialog in edit mode. */
    @FXML
    private void onEditLead() {
        Lead selected = leadsTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            AlertHelper.warn("Edit Lead", "Please select exactly one lead to edit.");
            return;
        }
        try {
            SceneManager.DialogHandle<LeadFormViewController> handle = SceneManager.openDialog(View.LEAD_FORM);
            handle.controller().openForEdit(selected.getLeadId(), this::onApplyFilter);
            handle.stage().showAndWait();
        } catch (Exception e) {
            AlertHelper.error(e);
        }
    }

    private void openLeadDetail(Lead lead) {
        if (lead == null) {
            return;
        }
        try {
            LeadDetailViewController controller = SceneManager.showInShell(View.LEAD_DETAIL);
            controller.setLead(lead.getLeadId());
        } catch (Exception e) {
            AlertHelper.error(e);
        }
    }

    /** UC09 SSD generateDrafts(qualifiedLeadIds) -> jobId; result via FxAsync + getLastResultCount (G1). */
    @FXML
    private void onGenerateDrafts() {
        List<Long> ids = selectedIds();
        if (ids.isEmpty()) {
            AlertHelper.warn("Generate Drafts", "Please select at least one qualified lead.");
            return;
        }
        try {
            Long jobId = outreachController.generateDrafts(ids);
            loadingIndicator.visibleProperty().unbind();
            batchRunning.set(true);
            generateDraftsButton.setText("Generating...");
            loadingIndicator.setVisible(true);
            FxAsync.onComplete(jobId, () -> {
                resetBatchUi();
                int ok = outreachController.getLastResultCount();
                int failed = outreachController.getLastFailureCount();
                AlertHelper.info("Drafts ready for review",
                        ok + " draft(s) generated." + (failed == 0 ? "" : "\n" + failed
                                + " lead(s) skipped (LLM failure or not in QUALIFIED stage).")
                                + "\n\nOpen a lead to review its draft (UC10).");
            }, error -> {
                resetBatchUi();
                AlertHelper.error(error);
            });
        } catch (BlmsException e) {
            AlertHelper.error(e);
        }
    }

    /** UC11 SSD sendApprovedEmails(leadIds) -> jobId; result via FxAsync + getLastResultCount (G1). */
    @FXML
    private void onSendEmails() {
        List<Long> ids = selectedIds();
        if (ids.isEmpty()) {
            AlertHelper.warn("Send Emails", "Please select at least one lead with an approved draft.");
            return;
        }
        if (!AlertHelper.confirm("Send Emails", "Send the approved draft of " + ids.size() + " selected lead(s)?")) {
            return;
        }
        try {
            Long jobId = outreachController.sendApprovedEmails(ids);
            loadingIndicator.visibleProperty().unbind();
            batchRunning.set(true);
            sendEmailsButton.setText("Sending...");
            loadingIndicator.setVisible(true);
            FxAsync.onComplete(jobId, () -> {
                resetBatchUi();
                int sent = outreachController.getLastResultCount();
                int failed = outreachController.getLastFailureCount();
                AlertHelper.info("Dispatch completed", sent + " email(s) sent - those leads are now CONTACTED."
                        + (failed == 0 ? "" : "\n" + failed + " failed (invalid recipient) - see the lead's profile."));
                onApplyFilter();
            }, error -> {
                resetBatchUi();
                AlertHelper.error(error);
                onApplyFilter();
            });
        } catch (BlmsException e) {
            AlertHelper.error(e);
        }
    }

    private List<Long> selectedIds() {
        return leadsTable.getSelectionModel().getSelectedItems().stream().map(Lead::getLeadId).toList();
    }

    private void resetBatchUi() {
        batchRunning.set(false);
        generateDraftsButton.setText("Generate drafts");
        sendEmailsButton.setText("Send emails");
        loadingIndicator.setVisible(false);
    }
}
