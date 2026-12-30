import jdk.jfr.consumer.*;
import java.nio.file.Path; import java.util.*;
public class Diag2 {
  record T(long tid,long jfrStart,long jfrEnd,long startMs,long durNs,String req){}
  public static void main(String[] a)throws Exception{
    Map<Long,List<T>> m=new HashMap<>(); List<RecordedEvent> sl=new ArrayList<>();
    try(RecordingFile rf=new RecordingFile(Path.of(a[0]))){while(rf.hasMoreEvents()){RecordedEvent e=rf.readEvent();String n=e.getEventType().getName();
      if(n.equals("dev.commonpooldoctor.CpDTaskExec")){long tid=e.getThread()==null?-1:e.getThread().getJavaThreadId();long sms=-1,dur=-1;String rq=null;try{sms=e.getLong("startEpochMillis");}catch(Throwable t){}try{dur=e.getLong("durationNanos");}catch(Throwable t){}try{rq=e.getString("requestId");}catch(Throwable t){}m.computeIfAbsent(tid,k->new ArrayList<>()).add(new T(tid,e.getStartTime().toEpochMilli(),e.getEndTime().toEpochMilli(),sms,dur,rq));}
      else if(n.equals("jdk.ThreadSleep")) sl.add(e);}}
    int tot=0,wallOk=0,jfrOk=0,jfrStartAfter=0;
    for(RecordedEvent e:sl){String th=e.getThread()==null?null:e.getThread().getJavaName();if(th==null||!th.startsWith("ForkJoinPool"))continue;if(e.getDuration().toMillis()<10)continue;tot++;
      long bs=e.getStartTime().toEpochMilli(),be=bs+e.getDuration().toMillis();long tid=e.getThread().getJavaThreadId();
      for(T t:m.getOrDefault(tid,List.of())){
        long wEnd=t.startMs+t.durNs/1000000;
        if(bs>=t.startMs-10&&bs<=wEnd+10)wallOk++;
        long js=t.jfrEnd-t.durNs/1000000;
        if(bs>=js-10&&bs<=t.jfrEnd+10)jfrOk++;
        if(bs<js-10)jfrStartAfter++;
        break;}}
    System.out.println("sleeps="+tot+" wallStartInside(firstTaskOnThread approx)="+wallOk+" jfrStartInside="+jfrOk+" blockBeforeReconstructedStart="+jfrStartAfter);
    // print one thread chronology
    for(List<T> v:m.values()){for(T t:v){System.out.println("T tid="+t.tid()+" jfrStart="+t.jfrStart()+" jfrEnd="+t.jfrEnd+" startMs="+t.startMs+" durMs="+(t.durNs/1000000)+" reconStart="+(t.jfrEnd-t.durNs/1000000)+" req="+t.req);}break;}
  }
}