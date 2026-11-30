variable "budget_alert_emails" {
  description = "예산 알림 예비 수신 이메일. 값은 terraform.tfvars(git 제외)에 넣는다 (공개 저장소에 이메일 안 남기기)"
  type        = list(string)
  default     = []
}
