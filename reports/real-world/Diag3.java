import jdk.jfr.consumer.*;
import java.nio.file.Path; import java.util.*;
public class Diag3 {
  record T(long tid,long startMs,long durNs,String req){}
  public static void main(String[] a)throws Exception{
    Map<Long,List<T>> m=new HashMap<>(); List<RecordedEvent> sl=new ArrayList<>();
    try(RecordingFile rf=new RecordingFile(Path.of(a[0]))){while(rf.hasMoreEvents()){RecordedEvent e=rf.readEvent();String n=e.getEventType().getName();
      if(n.equals("dev.commonpooldoctor.CpDTaskExec")){long tid=e.getThread()==null?-1:e.getThread().getJavaThreadId();long sms=-1,dur=-1;String rq=null;try{sms=e.getLong("startEpochMillis");}catch(Throwable t){}try{dur=e.getLong("durationNanos");}catch(Throwable t){}try{rq=e.getString("requestId");}catch(Throwable t){}m.computeIfAbsent(tid,k->new ArrayList<>()).add(new T(tid,sms,dur,rq));}
      else if(n.equals("jdk.ThreadSleep")) sl.add(e);}}
    List<Long> lags=new ArrayList<>();
    for(RecordedEvent e:sl){String th=e.getThread()==null?null:e.getThread().getJavaName();if(th==null||!th.startsWith("ForkJoinPool"))continue;if(e.getDuration().toMillis()<10)continue;
      long bs=e.getStartTime().toEpochMilli(); long tid=e.getThread().getJavaThreadId();
      Long best=null;
      for(T t:m.getOrDefault(tid,List.of())){ long lag=bs-t.startMs; if(lag>=-1000 && (best==null||lag<best)) best=lag; }
      if(best!=null) lags.add(best); }
    Collections.sort(lags);
    System.out.println("sleepsWithTaskCandidate="+lags.size());
    if(!lags.isEmpty()){ System.out.println("lag min="+lags.get(0)+" p50="+lags.get(lags.size()/2)+" max="+lags.get(lags.size()-1));
      Map<Long,Integer> h=new TreeMap<>(); for(long l:lags) h.merge(l/10*10,1,Integer::sum); h.forEach((k,v)->System.out.println("lagBucket10ms "+k+" count="+v)); }
  }
}