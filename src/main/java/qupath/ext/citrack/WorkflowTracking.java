package qupath.ext.citrack;

import com.google.gson.*;
import javafx.application.Platform;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.RegionRequest;
import qupath.lib.objects.PathObject;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferUShort;
import java.io.*;
import java.util.*;
import java.nio.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.function.*;

public final class WorkflowTracking {
    private static final Gson JSON = new Gson();
    private WorkflowTracking() {}
    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject settings) {
        return CITrackastraExtension.configure(owner,sample,settings);
    }
    public static void validateRunSettings(JsonObject cfg) {
        try {
            var channel = cfg.getAsJsonPrimitive("channel");
            if (channel != null && channel.isNumber() && channel.getAsDouble() >= 1
                    && channel.getAsDouble() <= 1024 && channel.getAsDouble() == channel.getAsInt()
                    && cfg.getAsJsonPrimitive("movie").isBoolean()
                    && Set.of("general_2d","ctc").contains(cfg.get("model").getAsString())
                    && Set.of("greedy","greedy_nodiv").contains(cfg.get("mode").getAsString())
                    && Set.of("auto","cpu","cuda").contains(cfg.get("device").getAsString())) return;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Open CI Trackastra settings and check model, channel, device, division and movie options.", invalid);
        }
        throw new IllegalArgumentException("Check CI Trackastra settings. Channels start at 1.");
    }
    private static void check(BooleanSupplier cancel) {
        if(cancel.getAsBoolean() || Thread.currentThread().isInterrupted())throw new CancellationException();
    }
    private static void fx(Runnable action) throws Exception {
        if(Platform.isFxApplicationThread()){action.run();return;}
        var task=new FutureTask<Void>(action,null);
        Platform.runLater(task);
        task.get();
    }
    private static List<ImageData<BufferedImage>> opened(QuPathGUI gui,Project<BufferedImage> project,ProjectImageEntry<BufferedImage> entry){
        if(gui.getProject()!=project)throw new IllegalStateException("Project changed.");
        var open=gui.getViewerManager().getAllViewers().stream().map(v->v.getImageData())
                .filter(d->d!=null && entry.equals(project.getEntry(d))).distinct().toList();
        if(open.stream().anyMatch(ImageData::isChanged))throw new IllegalStateException("Save image changes before tracking.");
        return open;
    }
    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries,JsonObject settings,Path directory,
            BooleanSupplier cancel,BiConsumer<Double,String> progress)throws Exception {
        validateRunSettings(settings);
        if(entries.isEmpty() || entries.size() > (settings.get("movie").getAsBoolean()?16:32))
            throw new IllegalArgumentException("Select 1–16 movies per run, or up to 32 without overlays.");
        var work=Files.createTempDirectory(directory,"track-");
        var jobs=new JsonArray();
        var ids=new ArrayList<List<UUID>>();
        var before=new ArrayList<java.nio.file.attribute.FileTime>();
        try {
            for(int i=0;i<entries.size();i++){
                check(cancel);
                var entry=entries.get(i);
                if(gui!=null)fx(()->opened(gui,project,entry));
                before.add(Files.getLastModifiedTime(entry.getEntryPath().resolve("data.qpdata")));
                progress.accept(.32*i/entries.size(),"Reading "+entry.getImageName());
                var data=entry.readImageData();
                try(var server=data.getServer()){
                    var objects=new ArrayList<UUID>();
                    var sub=Files.createDirectory(work.resolve(""+i));
                    jobs.add(export(data,entry.getImageName(),objects,settings.get("channel").getAsInt()-1,sub,cancel));
                    ids.add(objects);
                }
            }
            progress.accept(.34,"Linking detections with Trackastra");
            invoke(settings,jobs,work,cancel);
            for(int i=0;i<entries.size();i++){
                check(cancel);
                var entry=entries.get(i);
                var stamp=before.get(i);
                var data=entry.readImageData();
                try(var server=data.getServer()){
                    var objects=new HashMap<UUID,PathObject>();
                    for(var o:data.getHierarchy().getDetectionObjects())objects.put(o.getID(),o);
                    var index=ids.get(i);
                    var seen=new HashSet<Integer>();
                    try(var input=Files.newBufferedReader(work.resolve(i+"/tracks.csv"))){
                        var fields=input.readLine().split(",");
                        for(String line;(line=input.readLine())!=null;){
                            var row=line.split(",");
                            int n=Integer.parseInt(row[0]);
                            var obj=objects.get(index.get(n));
                            if(obj==null || !seen.add(n) || row.length!=fields.length)
                                throw new IOException("Detection/result mismatch.");
                            try(var ml=obj.getMeasurementList()){
                                for(int j=1;j<fields.length;j++)
                                    ml.put("Tracking: "+fields[j],row[j].equals("nan")?Double.NaN:Double.parseDouble(row[j]));
                            }
                        }
                    }
                    if(seen.size()!=index.size())throw new IOException("Missing tracking results.");
                    Runnable save=()->{
                        var open=gui==null?List.<ImageData<BufferedImage>>of():opened(gui,project,entry);
                        try{
                            if(!stamp.equals(Files.getLastModifiedTime(entry.getEntryPath().resolve("data.qpdata"))))
                                throw new IOException("Saved detections changed while tracking.");
                            entry.saveImageData(data);
                        }catch(IOException e){throw new UncheckedIOException(e);}
                        for(var shown:open){
                            shown.getHierarchy().getSelectionModel().clearSelection();
                            shown.getHierarchy().setHierarchy(data.getHierarchy());
                            shown.setChanged(false);
                        }
                    };
                    if(gui==null)save.run();else fx(save);
                }
            }
            Files.move(work.resolve("analysis.zip"),directory.resolve("analysis.zip"));
            for(int i=0;i<entries.size();i++) Files.move(work.resolve(""+i),directory.resolve("image-"+entries.get(i).getID()));
            progress.accept(1.0,"Saved tracks and measurements");
            return List.copyOf(entries);
        } finally {
            try(var all=Files.walk(work)){
                for(var path:all.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
            }
        }
    }

    private static JsonObject export(ImageData<BufferedImage> data,String name,List<UUID> ids,int channel,
            Path sub,BooleanSupplier cancel)throws IOException{
        var server=data.getServer();
        var cal=server.getPixelCalibration();
        int nt=server.nTimepoints(),w=server.getWidth(),h=server.getHeight();
        if(nt<2||server.nZSlices()!=1)throw new IOException("Trackastra requires 2D + time. Project Z stacks first.");
        if(channel<0||channel>=server.nChannels())throw new IOException("Tracking channel not present in "+name);
        double sx=cal.getPixelWidthMicrons(),sy=cal.getPixelHeightMicrons();
        if(!(sx>0 && sy>0 && Double.isFinite(sx+sy)))throw new IOException("Calibrate XY in µm before tracking.");
        var byTime=new HashMap<Integer,List<PathObject>>();
        for(var obj:data.getHierarchy().getDetectionObjects())if(obj.hasROI()){
            var roi=obj.getROI();
            byTime.computeIfAbsent(roi.getT(),t->new ArrayList<>()).add(obj);
        }
        var times=new ArrayList<Double>();
        var labelImage=new BufferedImage(w,h,BufferedImage.TYPE_USHORT_GRAY);
        var buf=ByteBuffer.allocate(Math.multiplyExact(w,4)).order(ByteOrder.LITTLE_ENDIAN);
        var line=new float[w];
        var pixels=((DataBufferUShort)labelImage.getRaster().getDataBuffer()).getData();
        try(var raw=new BufferedOutputStream(Files.newOutputStream(sub.resolve("frames.bin")));
            var mask=new BufferedOutputStream(Files.newOutputStream(sub.resolve("labels.bin")));
            var index=Files.newBufferedWriter(sub.resolve("objects.csv"))){
            for(int t=0;t<nt;t++){
                check(cancel);
                double sec=cal.getTimepoint(t)*cal.getTimeUnit().toNanos(1)/1e9;
                if(Double.isFinite(sec))times.add(sec);
                var raster=server.readRegion(RegionRequest.createInstance(server.getPath(),1,0,0,w,h,0,t)).getRaster();
                for(int y=0;y<h;y++){
                    raster.getSamples(0,y,w,1,channel,line);
                    buf.asFloatBuffer().put(line);
                    raw.write(buf.array());
                }
                Arrays.fill(pixels,(short)0);
                var objects=byTime.getOrDefault(t,List.of()).stream()
                        .sorted(Comparator.comparingDouble((PathObject o)->o.getROI().getArea()).reversed()).toList();
                if(objects.size()>65535)throw new IOException("Too many detections for a 16-bit instance mask.");
                var paint=new BufferedImage(w,h,BufferedImage.TYPE_BYTE_BINARY);
                var g=paint.createGraphics();
                try{
                    int label=0;
                    for(var obj:objects){
                        var r=obj.getROI();
                        int x0=Math.max(0,(int)Math.floor(r.getBoundsX())),y0=Math.max(0,(int)Math.floor(r.getBoundsY()));
                        int x1=Math.min(w,(int)Math.ceil(r.getBoundsX()+r.getBoundsWidth())),y1=Math.min(h,(int)Math.ceil(r.getBoundsY()+r.getBoundsHeight()));
                        ++label;
                        if(r.isArea()){
                            g.setColor(Color.BLACK);g.fillRect(x0,y0,x1-x0,y1-y0);
                            g.setColor(Color.WHITE);g.fill(r.getShape());
                            for(int y=y0;y<y1;y++)for(int x=x0;x<x1;x++)
                                if(paint.getRaster().getSample(x,y,0)!=0)pixels[y*w+x]=(short)label;
                        }else if(r.isPoint()){
                            int x=(int)r.getCentroidX(),y=(int)r.getCentroidY();
                            if(x>=0&&y>=0&&x<w&&y<h)pixels[y*w+x]=(short)label;
                        }else throw new IOException("Select area detections or spots.");
                        index.write(t+","+label+","+ids.size()+","+r.getCentroidX()+","+r.getCentroidY()+"\n");
                        ids.add(obj.getID());
                    }
                }finally{g.dispose();}
                for(int y=0;y<h;y++){
                    buf.asShortBuffer().put(pixels,y*w,w);
                    mask.write(buf.array(),0,w*2);
                }
            }
        }
        if(ids.isEmpty())throw new IOException("No saved detections on "+name);
        return JSON.toJsonTree(Map.of("name",name,"shape",List.of(nt,h,w),"sx",sx,"sy",sy,"seconds",times)).getAsJsonObject();
    }

    static void invoke(JsonObject settings, JsonArray jobs, Path work, BooleanSupplier cancel)throws Exception{
        var prefs=qupath.lib.gui.prefs.PathPrefs.userPathProperty().get();
        var home=prefs==null ? Path.of(".").toAbsolutePath().normalize() : Path.of(prefs).toAbsolutePath().getParent();
        var root=Path.of(System.getenv().getOrDefault("QUPATH_BASE",home.toString()));
        var python=System.getenv().getOrDefault("QUPATH_FULL_PYTHON",root.resolve("PythonEnvs/qupathenv/python.exe").toString());
        var cfg=settings.deepCopy();
        cfg.addProperty("root",System.getenv().getOrDefault("CI_TRACKASTRA_MODELS",root.resolve("models/trackastra").toString()));
        cfg.add("jobs",jobs);
        if(jobs.isEmpty())cfg.addProperty("validate",true);else cfg.remove("validate");
        for(String file:List.of("link.py","models.py","streaming.py")){
            try(var in=WorkflowTracking.class.getResourceAsStream(file)){Files.copy(in,work.resolve(file));}
        }
        var req=Files.writeString(work.resolve("tracking.json"),JSON.toJson(cfg));
        var log=work.resolve("tracking.log");
        var proc=new ProcessBuilder(python,"-X","utf8","-u",work.resolve("link.py").toString(),req.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try{
            while(!proc.waitFor(250,TimeUnit.MILLISECONDS))check(cancel);
            if(proc.exitValue()!=0){
                var text=Files.readString(log);
                throw new IOException("Trackastra: "+text.substring(Math.max(0,text.length()-750)));
            }
        }finally{
            if(proc.isAlive()){proc.destroyForcibly();proc.waitFor();}
        }
        for(int i=0;i<jobs.size();i++)for(String file:List.of("frames.bin","labels.bin","objects.csv"))
            Files.delete(work.resolve(i+"/"+file));
    }
}