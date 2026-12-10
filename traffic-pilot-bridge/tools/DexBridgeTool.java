import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.TreeMap;
import java.util.stream.Stream;
import brut.androlib.smali.SmaliBuilder;
import com.android.tools.smali.baksmali.BaksmaliOptions;
import com.android.tools.smali.baksmali.Adaptors.ClassDefinition;
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedClassDef;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder;
import com.android.tools.smali.dexlib2.writer.io.FileDataStore;

/** Uses the already-installed apktool's bundled smali engine; never executes target code. */
public final class DexBridgeTool {
    private static Map<String,String> normalized(Path path) throws Exception {
        DexBackedDexFile dex = new DexBackedDexFile(Files.readAllBytes(path),0);
        Map<String,String> result = new TreeMap<String,String>();
        for(int i=0;i<dex.classCount;i++) {
            DexBackedClassDef def=(DexBackedClassDef)dex.classSection.get(i);
            StringWriter text=new StringWriter();
            BaksmaliOptions options=new BaksmaliOptions(); options.sequentialLabels=true;
            new ClassDefinition(options,def).writeTo(new BaksmaliWriter(text));
            // DEX omits trailing zero/default static encoded values. Smali's writer
            // may make that legal omission during rebuilding; normalize only those
            // explicit defaults, never instructions, annotations or nonzero values.
            String canonical=text.toString().replaceAll("(?m)^(\\.field [^\\r\\n]+?) = (?:null|false|0x0(?:L|t|s)?|0\\.0(?:f|d)?)$", "$1");
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex=new StringBuilder(); for(byte value:hash)hex.append(String.format("%02x",value&255));
            result.put(def.getType(),hex.toString());
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        if("assemble".equals(args[0])) {
            DexBackedDexFile baseline=new DexBackedDexFile(Files.readAllBytes(Paths.get(args[1])),0);
            DexBuilder target=new DexBuilder(baseline.opcodes);
            SmaliBuilder assembler=new SmaliBuilder(baseline.opcodes.api);
            try(Stream<Path> paths=Files.walk(Paths.get(args[2]))) {
                for(Path path:(Iterable<Path>)paths.filter(p->p.toString().endsWith(".smali")).sorted()::iterator) {
                    if(!assembler.buildFile(path.toFile(),target))throw new IllegalStateException("Smali assembly failed");
                }
            }
            target.writeTo(new FileDataStore(Paths.get(args[3]).toFile()));
            System.out.println("Assembled using original DEX opcode API " + baseline.opcodes.api);
        } else if("verify".equals(args[0])) {
            Map<String,String> before=normalized(Paths.get(args[1]));
            Map<String,String> after=normalized(Paths.get(args[2]));
            if(!before.keySet().equals(after.keySet()))throw new IllegalStateException("Original class set changed");
            Set<String> allowed = new HashSet<String>();
            for (int index=3; index<args.length; index++) allowed.add(args[index]);
            if (allowed.isEmpty()) allowed.add("Ll3/a;");
            int changed=0;
            for(String type:before.keySet()) {
                if(!before.get(type).equals(after.get(type))) {
                    if(!allowed.contains(type))throw new IllegalStateException("Unexpected normalized class change: " + type);
                    changed++;
                }
            }
            if(changed!=allowed.size())throw new IllegalStateException("Expected exactly the allowed lifecycle classes to change");
            System.out.println("Verified " + before.size() + " original classes; changed allowlist " + allowed);
        } else if("dump".equals(args[0])) {
            DexBackedDexFile dex=new DexBackedDexFile(Files.readAllBytes(Paths.get(args[1])),0);
            for(int i=0;i<dex.classCount;i++) {
                DexBackedClassDef def=(DexBackedClassDef)dex.classSection.get(i);
                if(!def.getType().equals(args[2]))continue;
                StringWriter text=new StringWriter();
                BaksmaliOptions options=new BaksmaliOptions();options.sequentialLabels=true;
                new ClassDefinition(options,def).writeTo(new BaksmaliWriter(text));
                Files.write(Paths.get(args[3]),text.toString().getBytes(StandardCharsets.UTF_8));
            }
        } else if("classes".equals(args[0])) {
            for(String type:normalized(Paths.get(args[1])).keySet())System.out.println(type);
        } else throw new IllegalArgumentException("Unknown operation");
    }
}
