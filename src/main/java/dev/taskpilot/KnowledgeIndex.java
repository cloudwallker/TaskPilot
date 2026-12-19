package dev.taskpilot;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Immutable, session-independent local corpus. A run retains the snapshot it started with. */
public final class KnowledgeIndex {
    public record Document(String id, String title, String text) {
        public Document {
            if (id==null || !id.matches("D[1-9][0-9]{0,8}") || title==null || title.isBlank()
                    || title.length()>90 || text==null || text.isBlank() || text.length()>32_000)
                throw new IllegalArgumentException("资料格式或长度不正确");
        }
    }
    public record Source(String ref, String title, String text) {
        public String quote() { return "["+ref+"] "+title+"\n"+text; }
    }
    private record Passage(Source source, Map<String,Integer> counts, int length) {}
    private record Hit(Source source, double score) {}
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsHan}]+|[a-z0-9]+(?:[._-][a-z0-9]+)*");
    private static final Pattern REFERENCE = Pattern.compile("(?i)(?<![a-z0-9_])d[1-9][0-9]{0,8}(?:\\.[1-9][0-9]{0,5})?(?![a-z0-9_])");
    private static final Set<String> STOP = Set.of("一个","多少","哪些","怎么","什么","资料","文档",
            "根据","请问","这个","帮我","需要","一下","以及","是否","如何","的","了","是","我","请","的文","一下子",
            "the","for","in","of","a","is","an","with","and","how","to","what","from");
    private final Map<String,Document> documents = new LinkedHashMap<>();
    private final Map<String,Passage> passages = new LinkedHashMap<>();
    private final Map<String,Integer> frequency = new HashMap<>();
    private final double average;

    public KnowledgeIndex(List<Document> docs) {
        long length = 0;
        for (var doc : docs) {
            if (documents.putIfAbsent(doc.id(),doc)!=null) throw new IllegalArgumentException("资料编号冲突");
            String value = doc.text().strip();
            int number = 1;
            for (int start=0; start<value.length();) {
                int end = Math.min(start+420,value.length());
                if (end < value.length()) {
                    int boundary = Math.max(value.lastIndexOf('\n',end-1),value.lastIndexOf('。',end-1));
                    if (boundary >= start+240) end = boundary+1;
                    if (Character.isHighSurrogate(value.charAt(end-1))) end--;
                }
                String ref = doc.id()+"."+number++;
                var source = new Source(ref, doc.title(), value.substring(start,end).strip());
                Map<String,Integer> counts = new HashMap<>();
                for (String token:tokens(source.text())) counts.merge(token,1,Integer::sum);
                for (String token:tokens(doc.title())) counts.merge(token,3,Integer::sum);
                for (String term:counts.keySet()) frequency.merge(term,1,Integer::sum);
                int size = counts.values().stream().mapToInt(i->i).sum();
                passages.put(ref, new Passage(source,counts,size));
                length += size;
                if (end==value.length()) break;
                start=end-40;
                if (Character.isLowSurrogate(value.charAt(start))) start++;
            }
        }
        average = Math.max(1.0, (double)length/Math.max(1,passages.size()));
    }

    private static List<String> tokens(String input) {
        var result = new ArrayList<String>();
        var matcher = TOKEN.matcher(Normalizer.normalize(input,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String t = matcher.group();
            if (Character.UnicodeScript.of(t.codePointAt(0))==Character.UnicodeScript.HAN && t.length()>1) {
                int[] chars=t.codePoints().toArray();
                for(int i=1;i<chars.length;i++) result.add(new String(chars,i-1,2));
            } else result.add(t);
        }
        result.removeIf(STOP::contains);
        return result;
    }
    public List<Document> documents() { return List.copyOf(documents.values()); }
    public Document document(String id) {
        Document d=documents.get(id);
        if(d==null) throw new IllegalArgumentException("资料不存在，请先列出资料");
        return d;
    }
    public Source read(String ref) {
        var p = passages.get(ref.matches("D[1-9][0-9]*") ? ref+".1" : ref);
        if (p==null) throw new IllegalArgumentException("段落不存在，需使用 D编号.段号");
        return p.source();
    }
    public List<Source> search(String query) {
        if(query.isBlank() || query.length()>2048) throw new IllegalArgumentException("检索词长度无效");
        var ids=REFERENCE.matcher(query);
        var requested=new LinkedHashSet<String>();
        var exact=new LinkedHashSet<String>();
        while(ids.find()) {
            String ref=ids.group().toUpperCase(Locale.ROOT);
            int dot=ref.indexOf('.');
            if(dot>=0) exact.add(ref);
            else requested.add(ref);
        }
        var terms = new LinkedHashSet<>(tokens(query));
        var hits = new ArrayList<Hit>();
        for(var passage:passages.values()) {
            String ref=passage.source().ref();
            boolean direct=exact.contains(ref);
            if(!direct && (!requested.isEmpty() || !exact.isEmpty()) &&
                    !requested.contains(ref.substring(0,ref.indexOf('.')))) continue;
            double score=direct ? 100 : !requested.isEmpty() && ref.endsWith(".1") ? 0.01 : 0;
            for(String term:terms) {
                int tf=passage.counts().getOrDefault(term,0);
                if(tf==0) continue;
                int df=frequency.get(term);
                double idf=Math.log1p((passages.size()-df+0.5)/(df+0.5));
                score+=idf*tf*2.2/(tf+1.2*(0.25+0.75*passage.length()/average));
            }
            if(score>0) hits.add(new Hit(passage.source(),score));
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparing(h->h.source().ref()));
        return hits.stream().limit(3).map(Hit::source).toList();
    }
}
