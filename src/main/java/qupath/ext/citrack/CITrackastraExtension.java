package qupath.ext.citrack;

import com.google.gson.*;
import javafx.application.Platform;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.*;
import javafx.scene.image.*;
import javafx.geometry.Pos;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;
import qupath.lib.images.ImageData;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CITrackastraExtension implements QuPathExtension {
    static final String TITLE="CI Trackastra";
    private static final String GUIDE="https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#trackastra";
    private static Image logo(){return new Image(CITrackastraExtension.class.getResourceAsStream("workflow-step.png"));}
    private static ImageView icon(int size){
        var node=new ImageView(logo());node.setFitWidth(size);node.setFitHeight(size);return node;
    }
    public String getName(){return TITLE;}
    public String getDescription(){return "Link time-resolved QuPath detections and save calibrated tracks and overlays.";}
    public Version getQuPathVersion(){return Version.parse("v0.7.0");}
    public void installExtension(QuPathGUI gui){
        var menu=gui.getMenu("Extensions>"+TITLE,true);
        menu.setGraphic(icon(16));
        menu.getProperties().put("ci.guide",GUIDE);
        menu.getItems().setAll(action("Track detections…",()->start(gui,false)),
                action("Validate model and Python environment…",()->start(gui,true)),
                action("Open example Groovy script",()->{
                    var editor=new TextArea("""
                            import qupath.ext.citrack.WorkflowTracking
                            import com.google.gson.JsonParser
                            def cfg = JsonParser.parseString('{"model":"general_2d","mode":"greedy","device":"auto","channel":1,"movie":true}').asJsonObject
                            def dest = java.nio.file.Files.createTempDirectory(getProject().path.parent, "tracks-")
                            WorkflowTracking.run(getQuPath(), getProject(), [getProjectEntry()], cfg, dest, {false}, {f,s -> println s})
                            """);
                    editor.setEditable(false);
                    var d=CiUi.dialog();d.initOwner(gui.getStage());header(d,TITLE+" · Groovy");
                    d.getDialogPane().setContent(editor);d.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);d.show();
                }),action("Open documentation",()->QuPathGUI.openInBrowser(GUIDE)));
    }
    private static MenuItem action(String title,Runnable run){
        var item=CiUi.item(title);item.setOnAction(e->run.run());return item;
    }
    static void header(Dialog<?> d,String title){
        d.setTitle(title);
        var label=new Label(title,icon(26));
        label.setGraphicTextGap(10);
        label.setStyle("-fx-font-weight:bold;-fx-font-size:1.15em;");
        var help=CiUi.button("Help");help.setOnAction(e->QuPathGUI.openInBrowser(GUIDE));
        var row=new HBox(14,label,help);row.setAlignment(Pos.CENTER_LEFT);row.setStyle("-fx-padding:10;");
        d.getDialogPane().setHeader(row);
        d.setOnShowing(e->((Stage)d.getDialogPane().getScene().getWindow()).getIcons().setAll(logo()));
    }
    private static String value(JsonObject cfg,String key,String fallback){
        return cfg.has(key)?cfg.get(key).getAsString():fallback;
    }
    static JsonObject configure(Window owner,ImageData<BufferedImage> sample,JsonObject settings){
        return options(owner,settings,"Save step");
    }
    private static JsonObject options(Window owner,JsonObject settings,String action){
        var dialog=CiUi.<JsonObject>dialog();dialog.initOwner(owner);
        header(dialog,TITLE+" · "+(action.equals("Save step")?"Workflow settings":action));
        var model=new ComboBox<String>();model.getItems().setAll("general_2d","ctc");
        model.setValue(value(settings,"model","general_2d"));
        var device=new ComboBox<String>();device.getItems().setAll("auto","cpu","cuda");
        device.setValue(value(settings,"device","auto"));
        var channel=new Spinner<Integer>(1,1024,Integer.parseInt(value(settings,"channel","1")));
        channel.setEditable(false);
        var divisions=new CheckBox("Allow division into two daughter tracks");
        divisions.setSelected(value(settings,"mode","greedy").equals("greedy"));
        var movie=new CheckBox("Save a track overlay movie (GIF)");
        movie.setSelected(Boolean.parseBoolean(value(settings,"movie","true")));
        var note=new Label("Use saved detections on one Z plane across time. Each run replaces Tracking measurements. Without a physical clock, speed is reported per frame only.");
        note.setWrapText(true);note.setMaxWidth(420);
        var fields=new GridPane();fields.setHgap(20);fields.setVgap(9);
        fields.addRow(0,new Label("Tracking model"),model);
        fields.addRow(1,new Label("Device"),device);
        if(!action.equals("Validate"))fields.addRow(2,new Label("Image channel (1-based)"),channel);
        var pane=dialog.getDialogPane();
        pane.setContent(action.equals("Validate")?fields:new VBox(12,note,fields,divisions,movie));
        var ok=new ButtonType(action,ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL,ok);
        pane.lookupButton(ok).setStyle("-fx-background-color:#176d64;-fx-text-fill:white;-fx-font-weight:bold;");
        dialog.setResultConverter(button->{
            if(button!=ok)return null;
            channel.commitValue();
            var cfg=new JsonObject();cfg.addProperty("model",model.getValue());cfg.addProperty("device",device.getValue());
            cfg.addProperty("channel",channel.getValue());cfg.addProperty("movie",movie.isSelected());
            cfg.addProperty("mode",divisions.isSelected()?"greedy":"greedy_nodiv");
            return cfg;
        });
        return dialog.showAndWait().orElse(null);
    }
    private void start(QuPathGUI gui,boolean validate){
        var project=gui.getProject();
        if(!validate && project==null){new Alert(Alert.AlertType.INFORMATION,"Open a project first.").show();return;}
        List<ProjectImageEntry<BufferedImage>> entries=validate?List.of():CiUi.chooseImages(gui,gui.getStage(),
                project.getImageList(),List.of(),TITLE+" · Choose images","Select saved time series with detections.").orElse(List.of());
        if(!validate && entries.isEmpty())return;
        var cfg=options(gui.getStage(),new JsonObject(),validate?"Validate":"Track");
        if(cfg==null)return;
        var dialog=CiUi.<ButtonType>dialog();dialog.initOwner(gui.getStage());header(dialog,TITLE);
        var label=new Label("Preparing…");label.setWrapText(true);label.setMaxWidth(540);
        var bar=new ProgressBar();bar.setPrefWidth(450);
        var cancel=new AtomicBoolean();
        var pane=dialog.getDialogPane();pane.setContent(new VBox(10,label,bar));
        pane.getButtonTypes().add(ButtonType.CANCEL);
        dialog.setOnHidden(e->cancel.set(true));dialog.show();
        Thread.ofPlatform().daemon().start(()->{
            try{
                if(validate){
                    var tmp=Files.createTempDirectory("ci-track-check-");
                    try{WorkflowTracking.invoke(cfg,new JsonArray(),tmp,cancel::get);}
                    finally{try(var files=Files.walk(tmp)){for(var f:files.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(f);}}
                    Platform.runLater(()->label.setText("Python and "+cfg.get("model").getAsString()+" are ready."));
                }else{
                    var root=Files.createDirectories(project.getPath().getParent().resolve("ci-tracks"));
                    var dest=Files.createTempDirectory(root,"run-");
                    WorkflowTracking.run(gui,project,entries,cfg,dest,cancel::get,(fraction,text)->Platform.runLater(()->{
                        bar.setProgress(fraction);label.setText(text);
                    }));
                    Platform.runLater(()->{
                        label.setText("Saved to "+dest);
                        var open=CiUi.button("Open results folder");open.setOnAction(e->java.awt.Desktop.getDesktop().browseFileDirectory(dest.resolve("analysis.zip").toFile()));
                        ((VBox)pane.getContent()).getChildren().add(open);
                    });
                }
            }catch(Exception ex){Platform.runLater(()->label.setText("Tracking failed · "+ex.getMessage()));}
            finally{Platform.runLater(()->{bar.setProgress(1);pane.getButtonTypes().setAll(ButtonType.CLOSE);});}
        });
    }
}