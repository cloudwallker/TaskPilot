package dev.taskpilot;

import java.math.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import static dev.taskpilot.KnowledgeIndex.*;

/** In-process, read-only tools. The host constructs the registry and owns the resources. */
public final class AgentTools {
    public record Value(String text, List<Source> sources) {
        public Value {
            Objects.requireNonNull(text);
            sources = List.copyOf(sources);
        }
        public static Value plain(String text) { return new Value(text,List.of()); }
    }
    public record Tool(String name, String description, Function<String,Value> invoke) {
        public Tool {
            if (!name.matches("[a-z][a-z0-9_]{1,40}") || name.equals("answer") || description.isBlank())
                throw new IllegalArgumentException("工具名或说明无效");
            Objects.requireNonNull(invoke);
        }
    }
    private final Map<String,Tool> entries;
    private AgentTools(Map<String,Tool> entries) { this.entries=Collections.unmodifiableMap(entries); }
    public AgentTools with(Tool tool) {
        var copy = new LinkedHashMap<>(entries);
        if(copy.putIfAbsent(tool.name(),tool)!=null) throw new IllegalArgumentException("工具名已经注册");
        return new AgentTools(copy);
    }
    public List<String> names() { return List.copyOf(entries.keySet()); }
    public Map<String,String> descriptions() {
        Map<String,String> result = new LinkedHashMap<>();
        entries.forEach((k,v)->result.put(k,v.description()));
        return Collections.unmodifiableMap(result);
    }
    public Value execute(String name,String input) {
        Tool t = entries.get(name);
        if(t==null) throw new IllegalArgumentException("未注册工具");
        if(input==null || input.length()>2048 || input.contains("\0")) throw new IllegalArgumentException("参数无效");
        Value value = t.invoke().apply(input.strip());
        if(value.text().length()>4000 || value.sources().size()>4)
            throw new IllegalArgumentException("结果太长，请缩小检索范围");
        return value;
    }

    public static AgentTools standard(KnowledgeIndex index) {
        return new AgentTools(Map.of())
            .with(new Tool("search_docs","检索用户资料。输入精简关键词，多个词用空格分隔。",input -> {
                var sources=index.search(input);
                if(sources.isEmpty()) return Value.plain("没有找到相关资料，不得猜测资料中的数字。");
                return new Value(sources.stream().map(Source::quote).collect(Collectors.joining("\n\n")),sources);
            }))
            .with(new Tool("read_doc","读取指定段落。输入 D1.1 这样的编号。",input -> {
                var source=index.read(input);
                return new Value(source.quote(),List.of(source));
            }))
            .with(new Tool("list_docs","列出资料编号和标题。输入空字符串。",input -> {
                if(!input.isEmpty()) throw new IllegalArgumentException("列出资料无需参数");
                String titles=index.documents().stream().map(d->d.id()+" "+d.title()).collect(Collectors.joining("\n"));
                return Value.plain(titles.isBlank()?"资料库为空":titles);
            }))
            .with(new Tool("calculate","四则运算。输入仅包含数字、括号、百分号和运算符的表达式。",s ->
                    Value.plain(DecimalFormula.calculate(s))))
            .with(new Tool("current_time","当前日期时间。输入合法时区，例如 Asia/Shanghai 或 UTC。",s -> {
                try {
                    var now=ZonedDateTime.now(ZoneId.of(s)).withNano(0);
                    return Value.plain(now.toString());
                } catch(DateTimeException e) { throw new IllegalArgumentException("时区无效"); }
            }))
            .with(new Tool("table_stats","统计 CSV 数值列的总和、平均值、极值、中位数、P90 和不同数值个数。输入 资料编号|列名。",s -> stats(index,s)));
    }

    private static Value stats(KnowledgeIndex index,String input) {
        String[] parts=input.split("\\|",-1);
        if(parts.length!=2) throw new IllegalArgumentException("格式为 资料编号|列名");
        Document doc=index.document(parts[0].strip());
        var records=csvRecords(doc.text());
        if(records.size()<2) throw new IllegalArgumentException("至少需要表头和一行数据");
        var header=records.getFirst().fields();
        int col=header.indexOf(parts[1].strip());
        if(col<0 || header.lastIndexOf(parts[1].strip())!=col)
            throw new IllegalArgumentException("找不到唯一的指定列");
        BigDecimal sum=BigDecimal.ZERO,min=null,max=null;
        var amounts=new ArrayList<BigDecimal>(records.size()-1);
        for(int n=1;n<records.size();n++) {
            var record=records.get(n);
            var fields=record.fields();
            if(fields.size()!=header.size() || !fields.get(col).matches("[+-]?[0-9]{1,24}(?:\\.[0-9]{1,12})?"))
                throw new IllegalArgumentException("第 "+record.line()+" 行的列数或数值无效");
            var amount=new BigDecimal(fields.get(col));
            amounts.add(amount);
            sum=sum.add(amount);
            min=min==null ? amount : min.min(amount);
            max=max==null ? amount : max.max(amount);
        }
        int count=amounts.size();
        amounts.sort(BigDecimal::compareTo);
        BigDecimal median=amounts.get((count-1)/2).add(amounts.get(count/2)).divide(BigDecimal.TWO);
        // Nearest rank: ceil(0.9 * count), converted to a zero-based index.
        BigDecimal p90=amounts.get(count-count/10-1);
        int distinct=1;
        for(int i=1;i<count;i++)
            if(amounts.get(i).compareTo(amounts.get(i-1))!=0) distinct++;
        String average=sum.divide(BigDecimal.valueOf(count),8,RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString();
        var source=index.read(doc.id());
        return new Value("["+source.ref()+"] "+doc.title()+" · "+header.get(col)+" 共 "+count+" 行，合计 "+sum.toPlainString()
                +"，平均 "+average+"，最小 "+min.toPlainString()+"，最大 "+max.toPlainString()
                +"，中位数 "+median.stripTrailingZeros().toPlainString()
                +"，P90 "+p90.stripTrailingZeros().toPlainString()+"，不同数值 "+distinct+" 个",List.of(source));
    }

    private record CsvRecord(int line,List<String> fields) {}

    private static List<CsvRecord> csvRecords(String text) {
        // Normalize line endings and flush the last record even without a final newline.
        String csv=text.replace("\r\n","\n").replace('\r','\n')+"\n";
        var records=new ArrayList<CsvRecord>();
        var fields=new ArrayList<String>();
        int line=1,start=1;
        boolean quoted=false,closed=false;
        var value=new StringBuilder();
        for(int i=csv.startsWith("\ufeff")?1:0;i<csv.length();i++) {
            char c=csv.charAt(i);
            if(c=='\n') {
                line++;
                if(quoted) {
                    value.append(c);
                    continue;
                }
                String last=value.toString().strip();
                // A quoted empty field is a record, unlike a blank physical line.
                if(!fields.isEmpty() || closed || !last.isEmpty()) {
                    fields.add(last);
                    records.add(new CsvRecord(start,fields));
                    fields=new ArrayList<>();
                }
                start=line;
                value.setLength(0);
                closed=false;
            } else if(quoted && c=='"') {
                if(csv.charAt(i+1)=='"'){value.append(c);i++;}
                else {quoted=false;closed=true;}
            } else if(!quoted && c==',') {
                fields.add(value.toString().strip());
                value.setLength(0);
                closed=false;
            } else if(closed) {
                if(!Character.isWhitespace(c)) throw new IllegalArgumentException("第 "+start+" 行的 CSV 引号格式无效");
            } else if(!quoted && c=='"') {
                if(!value.isEmpty()) throw new IllegalArgumentException("第 "+start+" 行的 CSV 列格式无效");
                quoted=true;
            } else value.append(c);
        }
        if(quoted) throw new IllegalArgumentException("第 "+start+" 行的 CSV 引号未闭合");
        return records;
    }
}
