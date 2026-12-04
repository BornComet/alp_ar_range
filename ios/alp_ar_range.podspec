Pod::Spec.new do |s|
  s.name             = 'alp_ar_range'
  s.version          = '0.1.0'
  s.summary          = 'ARKit session that anchors a flat plate on the ground.'
  s.homepage         = 'https://pub.dev/packages/alp_ar_range'
  s.license          = { :type => 'MIT', :file => '../LICENSE' }
  s.author           = { 'Alpvengers' => 'dev@alpvengers.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'Classes/**/*'
  s.dependency 'Flutter'
  s.frameworks       = 'ARKit', 'SceneKit'
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
end
