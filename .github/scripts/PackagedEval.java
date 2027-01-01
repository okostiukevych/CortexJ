import io.cortexj.eval.runner.EvalSuiteFile;
import io.cortexj.data.json.JsonLinesFrame;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.schema.MessageTypeParser;

/** Run with only the release jars, never the reactor's test classpath. */
public final class PackagedEval {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("parquet")) writeRow();
        else {
            var path = Files.writeString(Path.of("numbers.jsonl"),
                    "{\"v\":9223372036854775808}\n{\"v\":9223372036854775809}\n");
            var values = JsonLinesFrame.read(path).column("v");
            if (!"9223372036854775808".equals(values.get(0)) || !"9223372036854775809".equals(values.get(1))) {
                throw new AssertionError("Shaded JSON reader lost distinct integer IDs");
            }
        }
        var test = EvalSuiteFile.load(Path.of(args[0] + ".yaml")).suite().cases().get(0);
        if (!"001".equals(test.id()) || !"4".equals(test.expected()) || !"2+2".equals(test.prompt())) {
            throw new AssertionError("Packaged dataset reader changed the evaluation row");
        }
    }

    private static void writeRow() throws Exception {
        var schema = MessageTypeParser.parseMessageType("message cases { required binary id (UTF8); "
                + "required binary prompt (UTF8); required binary expected (UTF8); }");
        var path = new org.apache.hadoop.fs.Path(Path.of("rows.parquet").toAbsolutePath().toUri());
        try (var writer = ExampleParquetWriter.builder(path).withType(schema).build()) {
            writer.write(new SimpleGroupFactory(schema).newGroup()
                    .append("id", "001").append("prompt", "2+2").append("expected", "4"));
        }
    }
}
