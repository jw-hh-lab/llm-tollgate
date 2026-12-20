output "instance_id" {
  value = module.compute.instance_id
}

output "public_ip" {
  value = module.compute.public_ip
}

output "public_dns" {
  value = module.compute.public_dns
}

output "api_url" {
  value = "https://${module.cdn.domain_name}"
}

output "github_actions_role_arn" {
  value = module.github_actions.role_arn
}
output "github_plan_role_arn" {
  value = module.github_actions.plan_role_arn
}
