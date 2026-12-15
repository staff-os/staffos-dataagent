
package io.staffos.dataagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class DataAgentApplication {
	public static void main(String[] args) {
		if (args.length == 1 && "--verify-upload-recovery".equals(args[0])) {
			try {
				FileRecovery.verify(java.nio.file.Path.of("/app/files"), System.in);
			} catch (Exception e) {
				// 恢复用例不可输出数据库地址、异常详情和传入的文件元数据。
				System.err.println("只读文件核验失败，请检查上传库与备份批次");
				System.exit(1);
			}
			return;
		}
		SpringApplication.run(DataAgentApplication.class, args);
	}
}
