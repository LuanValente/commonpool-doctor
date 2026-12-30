import jdk.jfr.consumer.*;
import java.nio.file.Path; import java.util.*;
public class Diag4 {
  record T(long tid,String th,long startMs,long durNs,String req){}
  public static void main(String[] a)throws Exception{
    Map<Long,List<T>> m=new HashMap<>(); List<RecordedEvent> sl=new ArrayList<>();
    try(RecordingFile rf=new RecordingFile(Path.of(a[0]))){while(rf.hasMoreEvents()){RecordedEvent e=rf.readEvent();String n=e.getEventType().getName();
      if(n.equals("dev.commonpooldoctor.CpDTaskExec")){long tid=e.getThread()==null?-1:e.getThread().getJavaThreadId();long sms=-1,dur=-1;String rq=null,th=null;try{sms=e.getLong("startEpochMillis");}catch(Throwable t){}try{dur=e.getLong("durationNanos");}catch(Throwable t){}try{rq=e.getString("requestId");}catch(Throwable t){}try{th=e.getThread().getJavaName();}catch(Throwable t){}m.computeIfAbsent(tid,k->new ArrayList<>()).add(new T(tid,th,sms,dur,rq));}
      else if(n.equals("jdk.ThreadSleep")) sl.add(e);}}
    int shown=0;
    for(RecordedEvent e:sl){String th=e.getThread()==null?null:e.getThread().getJavaName();if(th==null||!th.startsWith("ForkJoinPool"))continue;if(e.getDuration().toMillis()<10)continue;
      long bs=e.getStartTime().toEpochMilli(); long tid=e.getThread().getJavaThreadId();
      List<T> ts=m.getOrDefault(tid,List.of());
      // nearest previous task by startMs
      T prev=null; for(T t:ts){ if(t.startMs<=bs && (prev==null||t.startMs>prev.startMs)) prev=t; }
      long lag = prev==null?Long.MIN_VALUE:bs-prev.startMs;
      boolean inside = prev!=null && bs<=prev.startMs+prev.durNs/1000000+10;
      if(!inside && shown<10){ shown++; System.out.println("SLEEP th="+th+" start="+bs+" durMs="+e.getDuration().toMillis()+" prevTask="+(prev==null?"none":prev.req()+" startMs="+prev.startMs+" end="+(prev.startMs+prev.durNs/1000000)+" lag="+lag)); }
    }
    System.out.println("shown outside="+shown);
  }
}